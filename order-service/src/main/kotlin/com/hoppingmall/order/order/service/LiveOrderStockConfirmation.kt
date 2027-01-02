package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime

@Component
class LiveOrderStockConfirmation(
    private val sagaEventLogRepository: SagaEventLogRepository,
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val inventoryCommandPort: InventoryCommandPort,
    private val transactionTemplate: TransactionTemplate,
    private val stockConfirmationMetrics: StockConfirmationMetrics,
    @Value("\${saga.timeout-ms:300000}") private val sagaTimeoutMs: Long
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${saga.timeout-scan-interval-ms:60000}")
    fun confirmOverdue() {
        val overdue = sagaEventLogRepository.findOverdueConfirmationsOfLiveOrders(
            LocalDateTime.now().minus(Duration.ofMillis(sagaTimeoutMs))
        )
        overdue.forEach { saga ->
            try {
                confirm(saga)
            } catch (e: Exception) {
                logger.warn("취소되지 않은 주문의 재고 확정 실패, 다음 주기에 다시 보냄: orderId={}", saga.orderId, e)
            }
        }
    }

    private fun confirm(saga: SagaEventLog) {
        val reservationIds = orderItemRepository.findByOrderId(saga.orderId).mapNotNull { it.reservationId }.distinct()
        val confirmed = reservationIds.isEmpty() || inventoryCommandPort.confirmReservations(reservationIds)
        val closed = transactionTemplate.execute { close(saga.id!!, saga.orderId, confirmed) }
        if (closed != true) return
        if (confirmed) {
            logger.info("취소되지 않은 주문의 재고를 시간 초과 뒤 확정: orderId={}", saga.orderId)
        } else {
            stockConfirmationMetrics.recordRefusedForLiveOrder()
            logger.error("취소되지 않은 주문의 재고를 확정하지 못함, 예약이 이미 풀림: orderId={}, reservationIds={}", saga.orderId, reservationIds)
        }
    }

    private fun close(sagaId: Long, orderId: Long, confirmed: Boolean): Boolean {
        orderRepository.lockById(orderId)
        val saga = sagaEventLogRepository.findByIdOrNull(sagaId) ?: return false
        if (!saga.isStockConfirmationOpen()) return false
        if (confirmed) {
            saga.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
        } else {
            if (orderRepository.findByIdOrNull(orderId)?.status !in CONFIRMABLE_STATUSES) return false
            saga.markAsTimedOut()
        }
        sagaEventLogRepository.save(saga)
        return true
    }

    companion object {
        private val CONFIRMABLE_STATUSES = setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.CANCEL_FAILED)
        val NOT_COMPENSATED_BY_TIMEOUT = CONFIRMABLE_STATUSES + OrderStatus.CANCEL_REQUESTED
    }
}
