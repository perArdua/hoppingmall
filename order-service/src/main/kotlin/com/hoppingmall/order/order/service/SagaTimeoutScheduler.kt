package com.hoppingmall.order.order.service

import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderCancelReason
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime

@Service
class SagaTimeoutScheduler(
    private val sagaEventLogRepository: SagaEventLogRepository,
    private val orderRepository: OrderRepository,
    private val paymentQueryPort: PaymentQueryPort,
    private val transactionalEventPublisher: TransactionalEventPublisher,
    private val transactionTemplate: TransactionTemplate,
    private val sagaCompensationMetrics: SagaCompensationMetrics,
    private val stockRestorationRecorder: StockRestorationRecorder,
    private val stockRestorationDelivery: StockRestorationDelivery,
    private val paymentReturnRecorder: PaymentReturnRecorder,
    @Value("\${saga.paid-timeout-ms:82800000}") private val paidTimeoutMs: Long = 82_800_000
) {
    private val logger = LoggerFactory.getLogger(SagaTimeoutScheduler::class.java)

    init {
        require(paidTimeoutMs < RESERVATION_HOLD_MS) {
            "saga.paid-timeout-ms는 product가 예약을 잡아 두는 24시간보다 짧아야 함: $paidTimeoutMs"
        }
    }

    @Value("\${saga.timeout-ms:300000}")
    private var sagaTimeoutMs: Long = 300_000

    @Scheduled(fixedDelayString = "\${saga.timeout-scan-interval-ms:60000}")
    fun checkTimedOutSagas() {
        val now = LocalDateTime.now()
        val timedOutSagas = sagaEventLogRepository.findTimedOutSagas(
            now.minus(Duration.ofMillis(sagaTimeoutMs)), now.minus(Duration.ofMillis(paidTimeoutMs))
        )
        if (timedOutSagas.isEmpty()) return

        logger.warn("타임아웃된 saga {} 건 감지", timedOutSagas.size)

        timedOutSagas.forEach { saga ->
            try {
                compensateTimedOutSaga(saga)
            } catch (e: Exception) {
                logger.error("saga 타임아웃 보상 실패: sagaId={}, orderId={}", saga.id, saga.orderId, e)
                sagaCompensationMetrics.recordFailed()
            }
        }
    }

    private fun compensateTimedOutSaga(timedOutSaga: SagaEventLog) {
        val sagaId = timedOutSaga.id!!
        val orderId = timedOutSaga.orderId
        val eventId = timedOutSaga.eventId
        val claimed = transactionTemplate.execute { claimTimedOutSaga(sagaId, orderId) } ?: false
        if (!claimed) return

        val payment = resolveReversalPayment(timedOutSaga)
        var restorationRecorded = false
        val compensated = transactionTemplate.execute {
            orderRepository.lockById(orderId)
            val saga = sagaEventLogRepository.findByIdOrNull(sagaId) ?: return@execute false
            if (!saga.isStockConfirmationOpen()) return@execute false

            val order = orderRepository.findByIdOrNull(orderId)
            if (order != null && leavesToConfirmation(sagaId, order)) return@execute false

            saga.markAsTimedOut()
            sagaEventLogRepository.save(saga)
            if (order == null) return@execute false
            if (order.status != OrderStatus.PAID || !order.isCancellable()) {
                logger.warn("타임아웃 보상 중 주문 상태가 바뀌어 역보상 생략: sagaId={}, orderId={}, status={}", sagaId, orderId, order.status)
                return@execute false
            }
            order.updateStatus(OrderStatus.CANCEL_REQUESTED)
            order.cancel(OrderCancelReason.STOCK_CONFIRM_TIMED_OUT)
            orderRepository.save(order)
            orderRepository.cancelPreparingShipping(orderId)
            restorationRecorded = stockRestorationRecorder.recordForSagaCancel(orderId)
            paymentReturnRecorder.record(orderId)

            transactionalEventPublisher.publishEvent(
                aggregateType = "Order",
                aggregateId = orderId.toString(),
                eventType = "PaymentReversalRequested",
                eventData = mapOf(
                    "eventType" to "PaymentReversalRequested",
                    "eventId" to "timeout-$eventId",
                    "orderId" to orderId,
                    "paymentId" to payment.paymentId,
                    "amount" to payment.amount.toPlainString(),
                    "userId" to order.buyerId,
                    "reason" to "SAGA_TIMEOUT"
                ),
                topic = KafkaTopics.PAYMENT_REVERSAL,
                partitionKey = orderId.toString()
            )
            transactionalEventPublisher.publishOrderCancelledNotification(orderId, order)
            true
        } ?: false

        if (compensated) {
            if (restorationRecorded) stockRestorationDelivery.deliverNow(orderId)
            sagaCompensationMetrics.recordTimeoutTriggered()
            logger.warn("saga 타임아웃 보상 완료: orderId={}, eventId={}", orderId, eventId)
        }
    }

    private fun resolveReversalPayment(saga: SagaEventLog): ReversalPayment {
        val paymentId = saga.paymentId?.takeIf { it > 0 }
        val amount = saga.paymentAmount
        if (paymentId != null && amount != null) return ReversalPayment(paymentId, amount)

        val payment = paymentQueryPort.findByOrderIdOrThrowIfUnavailable(saga.orderId)
        if (payment == null) {
            val reversal = ReversalPayment(paymentId ?: UNKNOWN_PAYMENT_ID, amount ?: BigDecimal.ZERO)
            logger.warn(
                "타임아웃 saga의 결제를 조회로 찾지 못해 아는 값으로 역보상 요청(결제 ID 0이면 payment가 주문 ID로 찾음): sagaId={}, orderId={}, paymentId={}, amount={}",
                saga.id, saga.orderId, reversal.paymentId, reversal.amount
            )
            return reversal
        }
        logger.info("타임아웃 saga에 결제 정보가 없어 주문 ID로 조회해 채움: sagaId={}, orderId={}, paymentId={}", saga.id, saga.orderId, payment.id)
        return ReversalPayment(payment.id, payment.amount)
    }

    private fun claimTimedOutSaga(sagaId: Long, orderId: Long): Boolean {
        orderRepository.lockById(orderId)
        val saga = sagaEventLogRepository.findByIdOrNull(sagaId) ?: return false
        if (saga.isTimedOut() || saga.isFullyCompleted()) return false
        val order = orderRepository.findByIdOrNull(orderId)
        if (order != null && leavesToConfirmation(sagaId, order)) return false
        if (saga.isTimeoutClaimed()) return true
        if (order?.status == OrderStatus.PAID && stockStillHeld(saga)) return false

        if (order == null || order.status != OrderStatus.PAID || !order.isCancellable()) {
            saga.markAsTimedOut()
            sagaEventLogRepository.save(saga)
            logger.warn("결제 완료 상태가 아닌 주문의 타임아웃 saga, 보상 생략: sagaId={}, orderId={}, status={}", sagaId, orderId, order?.status)
            return false
        }

        saga.claimTimeout()
        sagaEventLogRepository.save(saga)
        return true
    }

    private fun stockStillHeld(saga: SagaEventLog): Boolean =
        saga.createdAt.isAfter(LocalDateTime.now().minus(Duration.ofMillis(paidTimeoutMs)))

    private fun leavesToConfirmation(sagaId: Long, order: Order): Boolean {
        if (order.status !in LiveOrderStockConfirmation.NOT_COMPENSATED_BY_TIMEOUT) return false
        logger.warn("취소되지 않은 주문의 타임아웃 saga, 재고 확정에 맡김: sagaId={}, orderId={}, status={}", sagaId, order.id, order.status)
        return true
    }

    private data class ReversalPayment(val paymentId: Long, val amount: BigDecimal)

    companion object {
        private const val UNKNOWN_PAYMENT_ID = 0L
        private const val RESERVATION_HOLD_MS = 86_400_000L
    }
}
