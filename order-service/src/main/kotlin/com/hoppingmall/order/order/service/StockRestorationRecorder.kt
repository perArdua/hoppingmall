package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.StockRestoration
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
    fun record(orderId: Long) = insert(orderId, StockRestoration.PENDING)

    @Transactional(propagation = Propagation.MANDATORY)
    fun recordForSagaCancel(orderId: Long): Boolean {
        if (!refundRepository.existsByOrderIdAndStatusInAndDeletedAtIsNull(orderId, setOf(RefundStatus.COMPLETED))) {
            record(orderId)
            return true
        }
        val (reserved, unreserved) = orderItemRepository.findByOrderId(orderId).partition { it.reservationId != null }
        if (unreserved.isNotEmpty()) {
            log.warn("끝난 환불이 있어 취소된 주문의 예약 id 없는 항목은 재고 복원을 남기지 않음: orderId={}", orderId)
        }
        if (reserved.isEmpty()) return false
        insert(orderId, if (unreserved.isEmpty()) StockRestoration.PENDING else StockRestoration.RESERVATIONS_ONLY)
        return true
    }

    private fun insert(orderId: Long, status: String) {
        val now = LocalDateTime.now()
        stockRestorationRepository.insertIfAbsent(orderId, status, now, now.plus(Duration.ofMillis(firstRetryDelayMs)))
    }
}
