package com.hoppingmall.order.port

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.idempotency.IdempotencyConflictException
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException

@Component
class OrderStockReservation(
    private val inventoryCommandPort: InventoryCommandPort
) {

    fun reserveStock(items: List<Pair<Long, Int>>): Map<Long, String> =
        try {
            inventoryCommandPort.batchReserveStock(items)
        } catch (e: HttpClientErrorException.BadRequest) {
            if (productErrorCode(e) == PRODUCT_INSUFFICIENT_STOCK) throw OrderOutOfStockException()
            throw e
        } catch (e: HttpClientErrorException.TooManyRequests) {
            throw OrderBusyException()
        } catch (e: HttpClientErrorException.Conflict) {
            if (IdempotencyRequestContext.claimKey() != null) throw IdempotencyConflictException()
            throw e
        }

    private fun productErrorCode(e: HttpClientErrorException): String? =
        runCatching { errorBodyReader.readTree(e.responseBodyAsString).path("code").textValue() }.getOrNull()

    companion object {
        private const val PRODUCT_INSUFFICIENT_STOCK = "INV002"
        private val errorBodyReader = ObjectMapper()
    }
}
