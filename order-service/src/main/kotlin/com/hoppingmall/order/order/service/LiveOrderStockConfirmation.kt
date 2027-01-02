package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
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
    private val orderSagaConsumer: OrderSagaConsumer,
    @Value("\${order.stock-confirmation.first-delay-ms:10000}") private val firstDelayMs: Long = 10_000,
    @Value("\${order.stock-confirmation.retry-max-ms:60000}") private val retryMaxMs: Long = 60_000,
    @Value("\${order.stock-confirmation.batch-size:100}") private val batchSize: Int = 100,
    @Value("\${order.stock-confirmation.cycle-budget-ms:30000}") private val cycleBudgetMs: Long = 30_000
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    private enum class Closing { CONFIRMED, REFUSED_AFTER_PAID, REFUSED_PAID, LEFT }

    @Scheduled(fixedDelayString = "\${order.stock-confirmation.scan-interval-ms:5000}")
    fun confirmDue() {
        val startedAt = System.nanoTime()
        var failuresInRow = 0
        do {
            val due = findDue()
            for (saga in due) {
                if (Duration.ofNanos(System.nanoTime() - startedAt).toMillis() >= cycleBudgetMs) return
                when (confirmIfClaimed(saga)) {
                    true -> failuresInRow = 0
                    false -> failuresInRow++
                    null -> continue
                }
                if (failuresInRow == FAILURES_BEFORE_STOP) {
                    logger.warn("재고 확정이 연달아 {}번 실패해 이번 주기를 멈춤", failuresInRow)
                    return
                }
            }
        } while (due.size == batchSize)
    }

    private fun findDue(): List<SagaEventLog> {
        val now = LocalDateTime.now()
        return sagaEventLogRepository.findDueConfirmations(now, now.minus(Duration.ofMillis(firstDelayMs)), batchSize)
    }

    private fun confirmIfClaimed(saga: SagaEventLog): Boolean? =
        try {
            if (claim(saga)) {
                confirm(saga)
                true
            } else {
                null
            }
        } catch (e: Exception) {
            logger.warn("재고 확정을 끝내지 못함, 다시 보냄: orderId={}, attempts={}, cause={}", saga.orderId, saga.confirmAttempts + 1, e.toString())
            false
        }

    private fun claim(saga: SagaEventLog): Boolean {
        val delayMs = minOf(firstDelayMs shl minOf(saga.confirmAttempts + 1, MAX_SHIFT), retryMaxMs)
        val nextConfirmAt = LocalDateTime.now().plus(Duration.ofMillis(delayMs))
        return sagaEventLogRepository.claimConfirmation(saga.id!!, saga.confirmAttempts, nextConfirmAt) == 1
    }

    private fun confirm(saga: SagaEventLog) {
        val reservationIds = orderItemRepository.findByOrderId(saga.orderId).mapNotNull { it.reservationId }.distinct()
        val confirmed = reservationIds.isEmpty() || inventoryCommandPort.confirmReservations(reservationIds)
        when (transactionTemplate.execute { close(saga.id!!, saga.orderId, confirmed) }) {
            Closing.CONFIRMED -> logger.info("재고 확정을 다시 보내 확정함: orderId={}", saga.orderId)
            Closing.REFUSED_AFTER_PAID -> {
                stockConfirmationMetrics.recordRefusedForLiveOrder()
                logger.error("취소되지 않은 주문의 재고를 확정하지 못함, 예약이 이미 풀림: orderId={}, reservationIds={}", saga.orderId, reservationIds)
            }
            Closing.REFUSED_PAID -> orderSagaConsumer.compensateFailedConfirmation(saga.eventId, paymentCompletedOf(saga))
            else -> return
        }
    }

    private fun close(sagaId: Long, orderId: Long, confirmed: Boolean): Closing {
        orderRepository.lockById(orderId)
        val saga = sagaEventLogRepository.findByIdOrNull(sagaId) ?: return Closing.LEFT
        if (!saga.isStockConfirmationOpen()) return Closing.LEFT
        if (confirmed) {
            saga.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(saga)
            return Closing.CONFIRMED
        }
        return when (orderRepository.findByIdOrNull(orderId)?.status) {
            OrderStatus.PAID -> Closing.REFUSED_PAID
            in STATUSES_AFTER_PAID -> {
                saga.markAsTimedOut()
                sagaEventLogRepository.save(saga)
                Closing.REFUSED_AFTER_PAID
            }
            else -> Closing.LEFT
        }
    }

    private fun paymentCompletedOf(saga: SagaEventLog) = PaymentCompletedEvent(
        paymentId = saga.paymentId ?: 0,
        orderId = saga.orderId,
        userId = orderRepository.findByIdOrNull(saga.orderId)!!.buyerId,
        amount = saga.paymentAmount ?: BigDecimal.ZERO,
        transactionId = saga.eventId.removePrefix(OrderSagaConsumer.PAYMENT_COMPLETED_EVENT_PREFIX)
    )

    companion object {
        private const val FAILURES_BEFORE_STOP = 3
        private const val MAX_SHIFT = 10
        private val STATUSES_AFTER_PAID = setOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED, OrderStatus.CANCEL_FAILED)
        val NOT_COMPENSATED_BY_TIMEOUT = STATUSES_AFTER_PAID + OrderStatus.CANCEL_REQUESTED
    }
}
