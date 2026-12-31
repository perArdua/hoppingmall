package com.hoppingmall.order.port

import com.hoppingmall.idempotency.IdempotencyConflictException
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import org.springframework.stereotype.Component

@Component
class OrderStockReservation(
    private val inventoryCommandPort: InventoryCommandPort
) {

    fun reserveStock(items: List<Pair<Long, Int>>): Map<Long, String> =
        try {
            inventoryCommandPort.batchReserveStock(items)
        } catch (e: InventorySoldOutException) {
            throw OrderOutOfStockException()
        } catch (e: InventoryBusyException) {
            throw OrderBusyException()
        } catch (e: ReservationKeyConflictException) {
            throw conflictSeenByBuyer(e)
        } catch (e: InventoryRequestRefusedException) {
            throw if (e.status == InventoryRefusalStatus.CONFLICT) conflictSeenByBuyer(e) else e
        }

    private fun conflictSeenByBuyer(conflict: RuntimeException): RuntimeException =
        if (IdempotencyRequestContext.claimKey() != null) IdempotencyConflictException() else conflict
}
