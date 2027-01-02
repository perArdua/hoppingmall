package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.StockRestoration
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import com.hoppingmall.order.port.InventoryCommandPort
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.LocalDateTime

@Component
class StockRestorationDelivery(
    private val stockRestorationRepository: StockRestorationRepository,
    private val orderItemRepository: OrderItemRepository,
    private val inventoryCommandPort: InventoryCommandPort
) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun deliverNow(orderId: Long) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            log.info("바깥 트랜잭션이 끝나지 않아 재고 복원을 스케줄러에 맡김: orderId={}", orderId)
            return
        }
        runCatching { deliver(orderId) }
            .onFailure { log.warn("취소된 주문의 재고 복원 실패, 스케줄러가 다시 보냄: orderId={}", orderId, it) }
    }

    fun deliver(orderId: Long) {
        val status = stockRestorationRepository.findStatusByOrderId(orderId)
        if (status == null) {
            log.warn("재고 복원 행이 없어 재고를 돌리지 않음: orderId={}", orderId)
            return
        }
        if (status == StockRestoration.DONE) return

        val orderItems = orderItemRepository.findByOrderId(orderId)
        val reservationIds = orderItems.mapNotNull { it.reservationId }.distinct()
        if (reservationIds.isNotEmpty()) {
            inventoryCommandPort.cancelReservations(reservationIds)
            inventoryCommandPort.cancelConfirmedReservations(reservationIds)
        }
        if (status != StockRestoration.RESERVATIONS_ONLY) {
            orderItems.filter { it.reservationId == null }.forEach { item ->
                inventoryCommandPort.increaseStock(item.productId, item.quantity, "order-$orderId-item-${item.id}-restore")
            }
        }
        stockRestorationRepository.complete(orderId, LocalDateTime.now())
    }
}
