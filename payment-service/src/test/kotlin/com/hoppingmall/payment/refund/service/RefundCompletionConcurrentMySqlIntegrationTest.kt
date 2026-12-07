package com.hoppingmall.payment.refund.service

import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.KafkaPaymentEventPublisher
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import com.hoppingmall.payment.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

@DisplayName("같은 환불 완료 이벤트를 두 소비자가 동시에 처리할 때의 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundCompletionConcurrentMySqlIntegrationTest : MySqlJpaTestSupport() {

    private val reverts = CopyOnWriteArrayList<String>()

    private val recorder = object : TransactionalEventPublisher {
        override fun publishEvent(
            aggregateType: String,
            aggregateId: String,
            eventType: String,
            eventData: Any,
            topic: String,
            partitionKey: String?
        ) {
            if (topic == KafkaTopics.MEMBERSHIP_UPDATE_REQUEST) reverts.add((eventData as Map<*, *>)["eventId"] as String)
        }
    }

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var refundEventLogRepository: RefundEventLogRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @BeforeEach
    fun cleanPaymentTables() {
        listOf("refund_event_log_steps", "refund_event_logs", "payments")
            .forEach { jdbcTemplate.update("DELETE FROM $it") }
        reverts.clear()
    }

    @Test
    fun 같은_부분_환불_이벤트를_두_소비자가_동시에_처리해도_환불_누계는_한_번만_더해진다() {
        val payment = savedSucceededPayment()
        val event = refundEvent(payment)
        refundEventLogRepository.save(
            RefundEventLog(eventId = EVENT_ID, eventType = "REFUND_COMPLETED", refundId = REFUND_ID, orderId = ORDER_ID)
        )
        val staleLogs = List(2) { refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)!! }
        val barrier = CyclicBarrier(2)

        val futures = staleLogs.map { staleLog ->
            executor.submit {
                barrier.await(10, TimeUnit.SECONDS)
                TransactionTemplate(transactionManager).executeWithoutResult {
                    service().execute(event, staleLog)
                }
            }
        }
        futures.forEach { it.get(30, TimeUnit.SECONDS) }

        assertThat(refundedAmount(payment)).isEqualByComparingTo(REFUND_AMOUNT)
        assertThat(reverts).hasSize(1)
        assertThat(refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)!!.isStepCompleted(RefundEventLog.POINTS_REFUNDED)).isTrue()
    }

    @Test
    fun 앞선_처리가_끝난_뒤에_낡은_처리_기록으로_다시_와도_환불_누계를_다시_더하지_않는다() {
        val payment = savedSucceededPayment()
        val event = refundEvent(payment)
        refundEventLogRepository.save(
            RefundEventLog(eventId = EVENT_ID, eventType = "REFUND_COMPLETED", refundId = REFUND_ID, orderId = ORDER_ID)
        )
        val staleLog = refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)!!
        val freshLog = refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)!!

        TransactionTemplate(transactionManager).executeWithoutResult { service().execute(event, freshLog) }
        TransactionTemplate(transactionManager).executeWithoutResult { service().execute(event, staleLog) }

        assertThat(refundedAmount(payment)).isEqualByComparingTo(REFUND_AMOUNT)
        assertThat(reverts).hasSize(1)
        assertThat(staleLog.isStepCompleted(RefundEventLog.POINTS_REFUNDED)).isTrue()
    }

    private fun service() = RefundLocalOperationService(
        paymentRepository,
        mock(),
        mock(),
        refundEventLogRepository,
        mock(),
        PaymentEventService(KafkaPaymentEventPublisher(recorder)),
        mock()
    )

    private fun refundEvent(payment: Payment) = RefundCompletedEvent(
        eventId = EVENT_ID,
        refundId = REFUND_ID,
        orderId = payment.orderId,
        paymentId = payment.id!!,
        buyerId = USER_ID,
        refundAmount = REFUND_AMOUNT,
        pointRefundAmount = BigDecimal.ZERO,
        isFullRefund = false,
        couponId = null,
        items = emptyList()
    )

    private fun refundedAmount(payment: Payment): BigDecimal =
        jdbcTemplate.queryForObject("SELECT COALESCE(refunded_amount, 0) FROM payments WHERE id = ?", BigDecimal::class.java, payment.id)!!

    private fun savedSucceededPayment(): Payment {
        val payment = Payment.create(
            orderId = ORDER_ID,
            userId = USER_ID,
            amount = BigDecimal("89000"),
            method = PaymentMethod.CREDIT_CARD
        )
        payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-1205", completedAt = LocalDateTime.now())
        return paymentRepository.save(payment)
    }

    companion object {
        private const val USER_ID = 1205L
        private const val ORDER_ID = 12050L
        private const val REFUND_ID = 1L
        private const val EVENT_ID = "refund-completed-1"
        private val REFUND_AMOUNT = BigDecimal("30000")
    }
}
