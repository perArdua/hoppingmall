package com.hoppingmall.order.grpc

import com.hoppingmall.common.CommonErrorCode
import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.order.port.HttpInventoryCommandAdapter
import com.hoppingmall.order.port.InventoryBusyException
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.InventoryRefusalStatus
import com.hoppingmall.order.port.InventoryRequestRefusedException
import com.hoppingmall.order.port.InventorySoldOutException
import com.hoppingmall.order.port.ReservationKeyConflictException
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.TimeUnit

@Primary
@Component
class GrpcInventoryCommandAdapter(
    @GrpcClient("product-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub,
    private val httpAdapter: HttpInventoryCommandAdapter
) : InventoryCommandPort {

    private val log = LoggerFactory.getLogger(GrpcInventoryCommandAdapter::class.java)

    @CircuitBreaker(name = "inventory-command")
    override fun batchReserveStock(items: List<Pair<Long, Int>>): Map<Long, String> {
        val request = reserveRequest(items)
        val response = try {
            reserveResendingOnce(request)
        } catch (e: StatusRuntimeException) {
            throw refusalIn(e) ?: e
        }
        return reservationIdsIn(response)
    }

    override fun decreaseStock(productId: Long, quantity: Int) = httpAdapter.decreaseStock(productId, quantity)

    override fun increaseStock(productId: Long, quantity: Int, requestKey: String) =
        httpAdapter.increaseStock(productId, quantity, requestKey)

    override fun reserveStock(productId: Long, quantity: Int): String = httpAdapter.reserveStock(productId, quantity)

    override fun confirmReservations(reservationIds: List<String>): Boolean = httpAdapter.confirmReservations(reservationIds)

    override fun cancelReservations(reservationIds: List<String>) = httpAdapter.cancelReservations(reservationIds)

    override fun cancelConfirmedReservations(reservationIds: List<String>) =
        httpAdapter.cancelConfirmedReservations(reservationIds)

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
            if (e.status.code !in RESENT_ON) throw e
            log.warn("배치 재고 예약 답을 받지 못함, 같은 요청 키로 한 번 다시 보냄: requestKey={}, status={}", request.requestKey, e.status)
            reserve(request)
        }

    private fun reserve(request: BatchReserveStockRequest): BatchReserveStockResponse =
        stub.withDeadlineAfter(RESERVE_DEADLINE_SECONDS, TimeUnit.SECONDS).batchReserveStock(request)

    private fun reservationIdsIn(response: BatchReserveStockResponse): Map<Long, String> =
        when (response.outcomeCase) {
            BatchReserveStockResponse.OutcomeCase.RESERVED ->
                response.reserved.reservationsList.associate { it.productId to it.reservationId }
            BatchReserveStockResponse.OutcomeCase.SOLD_OUT -> throw InventorySoldOutException()
            BatchReserveStockResponse.OutcomeCase.BUSY -> throw InventoryBusyException(INVENTORY_BUSY)
            BatchReserveStockResponse.OutcomeCase.BUDGET_EXCEEDED -> throw InventoryBusyException(INVENTORY_BUDGET_EXCEEDED)
            BatchReserveStockResponse.OutcomeCase.KEY_CONFLICT -> throw ReservationKeyConflictException()
            BatchReserveStockResponse.OutcomeCase.OUTCOME_NOT_SET, null -> throw RuntimeException("배치 재고 예약 응답 없음")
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
        private const val RESERVE_DEADLINE_SECONDS = 6L
        private const val INVENTORY_BUSY = "INV005"
        private const val INVENTORY_BUDGET_EXCEEDED = "INV006"
        private val RESENT_ON = setOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)
        private val STORAGE_CONFLICTS = setOf(CommonErrorCode.INVALID_STATE.code, CommonErrorCode.DUPLICATE_RESOURCE.code)
    }
}
