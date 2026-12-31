package com.hoppingmall.product.grpc

import com.hoppingmall.common.BusinessException
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.budgetExceeded
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.busy
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.keyConflict
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.reservation
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.reserved
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.shortStock
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.soldOut
import com.hoppingmall.product.internal.enums.AppliedRequestOperation
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import com.hoppingmall.product.inventory.service.HeldStockReader
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.InventoryReservationQueue
import net.devh.boot.grpc.server.service.GrpcService
import org.slf4j.LoggerFactory
import java.time.ZoneId

@GrpcService
class GrpcInventoryCommandService(
    private val inventoryCommandService: InventoryCommandService,
    private val reservationQueue: InventoryReservationQueue,
    private val heldStockReader: HeldStockReader,
    private val appliedRequestKeyGuard: AppliedRequestKeyGuard,
    private val rejections: InventoryCommandRejections
) : InventoryCommandServiceGrpcKt.InventoryCommandServiceCoroutineImplBase() {

    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun batchReserveStock(request: BatchReserveStockRequest): BatchReserveStockResponse {
        require(request.itemsCount > 0) { "items must not be empty" }
        val items = request.itemsList.map { it.productId to it.quantity }
        return try {
            val reservationIds = reservationQueue.inTurn(items, request.requestKey, CallReserveBudget.ofCurrentCall()) {
                inventoryCommandService.batchReserveStock(items, request.requestKey)
            }
            batchReserveStockResponse {
                reserved = reserved {
                    reservations.addAll(
                        reservationIds.map { (product, id) ->
                            reservation {
                                productId = product
                                reservationId = id
                            }
                        }
                    )
                }
            }
        } catch (e: InventoryInsufficientStockException) {
            rejected(InventoryCommandRejection.RESERVE_SOLD_OUT, e)
            batchReserveStockResponse { soldOut = soldOut { shortStocks.addAll(shortStocksOf(items)) } }
        } catch (e: InventoryBusyException) {
            rejectedAsBusy(InventoryCommandRejection.RESERVE_BUSY, e)
            batchReserveStockResponse { busy = busy {} }
        } catch (e: InventoryBudgetExceededException) {
            rejected(InventoryCommandRejection.RESERVE_BUDGET_EXCEEDED, e)
            batchReserveStockResponse { budgetExceeded = budgetExceeded {} }
        } catch (e: ReservationRequestKeyConflictException) {
            rejected(InventoryCommandRejection.RESERVE_KEY_CONFLICT, e)
            batchReserveStockResponse { keyConflict = keyConflict {} }
        }
    }

    override suspend fun batchConfirmReservations(
        request: BatchConfirmReservationsRequest
    ): BatchConfirmReservationsResponse {
        requireReservationIds(request.reservationIdsCount)
        return try {
            inventoryCommandService.confirmReservations(request.reservationIdsList.toList())
            batchConfirmReservationsResponse { confirmed = BatchConfirmReservationsResponseKt.confirmed {} }
        } catch (e: ReservationConfirmFailedException) {
            rejections.record(InventoryCommandRejection.CONFIRM_NOT_CONFIRMABLE)
            batchConfirmReservationsResponse { notConfirmable = BatchConfirmReservationsResponseKt.notConfirmable {} }
        }
    }

    override suspend fun batchCancelReservations(
        request: BatchCancelReservationsRequest
    ): BatchCancelReservationsResponse {
        requireReservationIds(request.reservationIdsCount)
        return try {
            inventoryCommandService.cancelReservations(request.reservationIdsList.toList())
            batchCancelReservationsResponse { done = BatchCancelReservationsResponseKt.done {} }
        } catch (e: InventoryBusyException) {
            rejectedAsBusy(InventoryCommandRejection.CANCEL_BUSY, e)
            batchCancelReservationsResponse { busy = BatchCancelReservationsResponseKt.busy {} }
        }
    }

    override suspend fun batchCancelConfirmedReservations(
        request: BatchCancelConfirmedReservationsRequest
    ): BatchCancelConfirmedReservationsResponse {
        requireReservationIds(request.reservationIdsCount)
        return try {
            inventoryCommandService.cancelConfirmedReservations(request.reservationIdsList.toList())
            batchCancelConfirmedReservationsResponse { done = BatchCancelConfirmedReservationsResponseKt.done {} }
        } catch (e: InventoryBusyException) {
            rejectedAsBusy(InventoryCommandRejection.CANCEL_CONFIRMED_BUSY, e)
            batchCancelConfirmedReservationsResponse { busy = BatchCancelConfirmedReservationsResponseKt.busy {} }
        }
    }

    override suspend fun increaseStock(request: IncreaseStockRequest): IncreaseStockResponse {
        appliedRequestKeyGuard.applyOnce(AppliedRequestOperation.INVENTORY_INCREASE, request.requestKey) {
            inventoryCommandService.increaseStock(request.productId, request.quantity)
        }
        return IncreaseStockResponse.getDefaultInstance()
    }

    private fun shortStocksOf(items: List<Pair<Long, Int>>): List<BatchReserveStockResponse.ShortStock> =
        heldStockReader.shortOf(items).map { short ->
            shortStock {
                productId = short.productId
                heldQuantity = short.heldQuantity
                mayReturn = short.mayReturn
                short.heldUntil?.let { heldUntilEpochMillis = it.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
            }
        }

    private fun requireReservationIds(count: Int) = require(count > 0) { "reservation_ids must not be empty" }

    private fun rejectedAsBusy(rejection: InventoryCommandRejection, e: InventoryBusyException) {
        rejections.record(rejection)
        log.debug("InventoryBusy: code={}", e.errorCode.code)
    }

    private fun rejected(rejection: InventoryCommandRejection, e: BusinessException) {
        rejections.record(rejection)
        log.warn("BusinessException: code={}, message={}", e.errorCode.code, e.errorCode.message)
    }
}
