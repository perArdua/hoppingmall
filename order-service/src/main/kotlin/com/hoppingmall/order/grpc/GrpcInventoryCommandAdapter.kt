package com.hoppingmall.order.grpc

import com.hoppingmall.common.CommonErrorCode
import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.common.grpc.TransientGrpcFailurePredicate
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.order.port.InventoryBusyException
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.InventoryRefusalStatus
import com.hoppingmall.order.port.InventoryRequestRefusedException
import com.hoppingmall.order.port.InventorySoldOutException
import com.hoppingmall.order.port.ReservationKeyConflictException
import com.hoppingmall.order.port.ShortStock
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsResponse
import com.hoppingmall.product.grpc.BatchCancelReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelReservationsResponse
import com.hoppingmall.product.grpc.BatchConfirmReservationsRequest
import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@Component
class GrpcInventoryCommandAdapter(
    @GrpcClient("product-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub
) : InventoryCommandPort {

    private val log = LoggerFactory.getLogger(GrpcInventoryCommandAdapter::class.java)

    private val noAnswer = TransientGrpcFailurePredicate()

    @CircuitBreaker(name = "inventory-command")
    override fun batchReserveStock(items: List<Pair<Long, Int>>): Map<Long, String> {
        val request = reserveRequest(items)
        return reservationIdsIn(readingRefusals { reserveResendingOnce(request) })
    }

    @CircuitBreaker(name = "inventory-command")
    @Retry(name = "inventory-confirm")
    override fun confirmReservations(reservationIds: List<String>): Boolean {
        val request = BatchConfirmReservationsRequest.newBuilder().addAllReservationIds(reservationIds).build()
        val response = readingRefusals { stubForOneAttempt().batchConfirmReservations(request) }
        return when (response.outcomeCase) {
            BatchConfirmReservationsResponse.OutcomeCase.CONFIRMED -> true
            BatchConfirmReservationsResponse.OutcomeCase.NOT_CONFIRMABLE -> false
            BatchConfirmReservationsResponse.OutcomeCase.OUTCOME_NOT_SET, null ->
                throw RuntimeException("재고 확정 응답 없음: reservationIds=$reservationIds")
        }
    }

    @CircuitBreaker(name = "inventory-command")
    override fun cancelReservations(reservationIds: List<String>) {
        val request = BatchCancelReservationsRequest.newBuilder().addAllReservationIds(reservationIds).build()
        val response = readingRefusals { stubForOneAttempt().batchCancelReservations(request) }
        when (response.outcomeCase) {
            BatchCancelReservationsResponse.OutcomeCase.DONE -> return
            BatchCancelReservationsResponse.OutcomeCase.BUSY -> throw InventoryBusyException(INVENTORY_BUSY)
            BatchCancelReservationsResponse.OutcomeCase.OUTCOME_NOT_SET, null ->
                throw RuntimeException("예약 취소 응답 없음: reservationIds=$reservationIds")
        }
    }

    @CircuitBreaker(name = "inventory-command")
    override fun cancelConfirmedReservations(reservationIds: List<String>) {
        val request = BatchCancelConfirmedReservationsRequest.newBuilder().addAllReservationIds(reservationIds).build()
        val response = readingRefusals { stubForOneAttempt().batchCancelConfirmedReservations(request) }
        when (response.outcomeCase) {
            BatchCancelConfirmedReservationsResponse.OutcomeCase.DONE -> return
            BatchCancelConfirmedReservationsResponse.OutcomeCase.BUSY -> throw InventoryBusyException(INVENTORY_BUSY)
            BatchCancelConfirmedReservationsResponse.OutcomeCase.OUTCOME_NOT_SET, null ->
                throw RuntimeException("확정된 예약 취소 응답 없음: reservationIds=$reservationIds")
        }
    }

    @CircuitBreaker(name = "inventory-command")
    override fun increaseStock(productId: Long, quantity: Int, requestKey: String) {
        val request = IncreaseStockRequest.newBuilder()
            .setProductId(productId)
            .setQuantity(quantity)
            .setRequestKey(requestKey)
            .build()
        readingRefusals { stubForOneAttempt().increaseStock(request) }
    }

    private fun reserveRequest(items: List<Pair<Long, Int>>): BatchReserveStockRequest =
        BatchReserveStockRequest.newBuilder()
            .setRequestKey(IdempotencyRequestContext.claimKey() ?: UUID.randomUUID().toString())
            .addAllItems(
                items.map { (productId, quantity) ->
                    BatchReserveStockRequest.Item.newBuilder().setProductId(productId).setQuantity(quantity).build()
                }
            )
            .build()

    private fun reserveResendingOnce(request: BatchReserveStockRequest): BatchReserveStockResponse =
        try {
            reserve(request)
        } catch (e: StatusRuntimeException) {
            if (!noAnswer.test(e)) throw e
            log.warn("배치 재고 예약 답을 받지 못함, 같은 요청 키로 한 번 다시 보냄: requestKey={}, status={}", request.requestKey, e.status)
            reserve(request)
        }

    private fun reserve(request: BatchReserveStockRequest): BatchReserveStockResponse =
        stubForOneAttempt().batchReserveStock(request)

    private fun stubForOneAttempt(): InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub =
        stub.withDeadlineAfter(ATTEMPT_DEADLINE_SECONDS, TimeUnit.SECONDS)

    private fun <T> readingRefusals(call: () -> T): T =
        try {
            call()
        } catch (e: StatusRuntimeException) {
            throw refusalIn(e) ?: e
        }

    private fun reservationIdsIn(response: BatchReserveStockResponse): Map<Long, String> =
        when (response.outcomeCase) {
            BatchReserveStockResponse.OutcomeCase.RESERVED ->
                response.reserved.reservationsList.associate { it.productId to it.reservationId }
            BatchReserveStockResponse.OutcomeCase.SOLD_OUT -> throw InventorySoldOutException(shortStocksIn(response.soldOut))
            BatchReserveStockResponse.OutcomeCase.BUSY -> throw InventoryBusyException(INVENTORY_BUSY)
            BatchReserveStockResponse.OutcomeCase.BUDGET_EXCEEDED -> throw InventoryBusyException(INVENTORY_BUDGET_EXCEEDED)
            BatchReserveStockResponse.OutcomeCase.KEY_CONFLICT -> throw ReservationKeyConflictException()
            BatchReserveStockResponse.OutcomeCase.OUTCOME_NOT_SET, null -> throw RuntimeException("배치 재고 예약 응답 없음")
        }

    private fun shortStocksIn(soldOut: BatchReserveStockResponse.SoldOut): List<ShortStock> =
        soldOut.shortStocksList.map {
            ShortStock(
                productId = it.productId,
                heldQuantity = it.heldQuantity,
                mayReturn = it.mayReturn,
                heldUntil = if (it.hasHeldUntilEpochMillis()) Instant.ofEpochMilli(it.heldUntilEpochMillis) else null
            )
        }

    private fun refusalIn(e: StatusRuntimeException): RuntimeException? {
        val errorCode = e.trailers?.get(GrpcErrorTrailers.ERROR_CODE)
        return when (e.status.code) {
            Status.Code.INVALID_ARGUMENT -> InventoryRequestRefusedException(InventoryRefusalStatus.INVALID_REQUEST, errorCode, e)
            Status.Code.NOT_FOUND -> InventoryRequestRefusedException(InventoryRefusalStatus.NOT_FOUND, errorCode, e)
            Status.Code.UNAUTHENTICATED -> InventoryRequestRefusedException(InventoryRefusalStatus.UNTRUSTED_CALLER, errorCode, e)
            Status.Code.FAILED_PRECONDITION -> InventoryRequestRefusedException(InventoryRefusalStatus.CONFLICT, errorCode, e)
            Status.Code.ABORTED -> InventoryBusyException(errorCode, e)
            Status.Code.INTERNAL ->
                if (errorCode in STORAGE_CONFLICTS) InventoryRequestRefusedException(InventoryRefusalStatus.CONFLICT, errorCode, e) else null
            else -> null
        }
    }

    companion object {
        private const val ATTEMPT_DEADLINE_SECONDS = 6L
        private const val INVENTORY_BUSY = "INV005"
        private const val INVENTORY_BUDGET_EXCEEDED = "INV006"
        private val STORAGE_CONFLICTS = setOf(CommonErrorCode.INVALID_STATE.code, CommonErrorCode.DUPLICATE_RESOURCE.code)
    }
}
