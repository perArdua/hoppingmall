package com.hoppingmall.product.grpc

import com.hoppingmall.common.BusinessException
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.budgetExceeded
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.busy
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.keyConflict
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.reservation
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.reserved
import com.hoppingmall.product.grpc.BatchReserveStockResponseKt.soldOut
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import com.hoppingmall.product.inventory.service.InventoryCommandService
import io.grpc.Context
import net.devh.boot.grpc.server.service.GrpcService
import org.slf4j.LoggerFactory

@GrpcService
class GrpcInventoryCommandService(
    private val inventoryCommandService: InventoryCommandService,
    private val rejections: InventoryCommandRejections
) : InventoryCommandServiceGrpcKt.InventoryCommandServiceCoroutineImplBase() {

    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun batchReserveStock(request: BatchReserveStockRequest): BatchReserveStockResponse {
        require(request.itemsCount > 0) { "items must not be empty" }
        val items = request.itemsList.map { it.productId to it.quantity }
        return try {
            val reservationIds = CallReserveBudget.within(Context.current().deadline) {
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
            batchReserveStockResponse { soldOut = soldOut {} }
        } catch (e: InventoryBusyException) {
            rejections.record(InventoryCommandRejection.RESERVE_BUSY)
            log.debug("InventoryBusy: code={}", e.errorCode.code)
            batchReserveStockResponse { busy = busy {} }
        } catch (e: InventoryBudgetExceededException) {
            rejected(InventoryCommandRejection.RESERVE_BUDGET_EXCEEDED, e)
            batchReserveStockResponse { budgetExceeded = budgetExceeded {} }
        } catch (e: ReservationRequestKeyConflictException) {
            rejected(InventoryCommandRejection.RESERVE_KEY_CONFLICT, e)
            batchReserveStockResponse { keyConflict = keyConflict {} }
        }
    }

    private fun rejected(rejection: InventoryCommandRejection, e: BusinessException) {
        rejections.record(rejection)
        log.warn("BusinessException: code={}, message={}", e.errorCode.code, e.errorCode.message)
    }
}
