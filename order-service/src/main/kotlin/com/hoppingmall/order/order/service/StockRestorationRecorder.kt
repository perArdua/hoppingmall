package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime

@Component
class StockRestorationRecorder(
    private val stockRestorationRepository: StockRestorationRepository,
    private val orderItemRepository: OrderItemRepository,
    private val refundRepository: RefundRepository,
    @Value("\${order.stock-restoration.first-retry-delay-ms:10000}") private val firstRetryDelayMs: Long
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(propagation = Propagation.MANDATORY)
    fun record(orderId: Long) {
        val now = LocalDateTime.now()
        stockRestorationRepository.insertIfAbsent(orderId, now, now.plus(Duration.ofMillis(firstRetryDelayMs)))
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun recordItemsWithoutReservation(orderId: Long): Boolean {
        if (orderItemRepository.findByOrderId(orderId).none { it.reservationId == null }) return false
        return recordUnlessRefundCompleted(orderId)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun recordUnlessRefundCompleted(orderId: Long): Boolean {
        if (refundRepository.existsByOrderIdAndStatusInAndDeletedAtIsNull(orderId, setOf(RefundStatus.COMPLETED))) {
            log.warn("끝난 환불이 있어 취소된 주문의 재고 복원을 남기지 않음: orderId={}", orderId)
            return false
        }
        record(orderId)
        return true
    }
}
