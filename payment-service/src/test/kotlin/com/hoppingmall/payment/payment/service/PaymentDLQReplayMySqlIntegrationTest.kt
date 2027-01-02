package com.hoppingmall.payment.payment.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.dlq.domain.DeadLetterMessage
import com.hoppingmall.dlq.domain.repository.DLQMessageRepository
import com.hoppingmall.dlq.metrics.DLQMetrics
import com.hoppingmall.dlq.publisher.NoOpDLQMessagePublisher
import com.hoppingmall.dlq.reprocess.DLQReprocessors
import com.hoppingmall.dlq.service.DLQCommandService
import com.hoppingmall.dlq.service.DLQScheduler
import com.hoppingmall.outbox.scheduler.OutboxPublishWaker
import com.hoppingmall.outbox.service.OutboxEventWriter
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.config.JpaConfig
import com.hoppingmall.payment.config.PaymentConsumerGroups
import com.hoppingmall.payment.config.PaymentDLQReprocessorConfig
import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.outbox.service.TransactionalEventPublisherImpl
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.strategy.CompensationEventHandlerRegistry
import com.hoppingmall.payment.payment.service.strategy.PaymentCancellationRequestedHandler
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.point.service.PointEventConsumer
import com.hoppingmall.payment.point.service.strategy.PointEarnRateStrategy
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.OrderSummaryQueryPort
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import com.hoppingmall.payment.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.payment.refund.service.RefundCompletionConsumer
import com.hoppingmall.payment.refund.service.RefundLocalOperationService
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("결제 서비스 DLQ 재처리의 트랜잭션 경계 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(
    JpaConfig::class,
    DLQCommandService::class,
    DLQReprocessors::class,
    NoOpDLQMessagePublisher::class,
    PaymentDLQReprocessorConfig::class,
    PaymentCompensationConsumer::class,
    CompensationEventLogService::class,
    CompensationEventHandlerRegistry::class,
    PaymentCancellationRequestedHandler::class,
    PaymentCommandServiceImpl::class,
    PaymentEventService::class,
    KafkaPaymentEventPublisher::class,
    RefundCompletionConsumer::class,
    RefundLocalOperationService::class,
    OutboxEventWriter::class,
    PaymentDLQReplayMySqlIntegrationTest.TestConfig::class
)
class PaymentDLQReplayMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var dlqCommandService: DLQCommandService

    @Autowired
    private lateinit var dlqMessageRepository: DLQMessageRepository

    @Autowired
    private lateinit var paymentCommandService: PaymentCommandService

    @Autowired
    private lateinit var refundLocalOperationService: RefundLocalOperationService

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var refundEventLogRepository: RefundEventLogRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var eventPublisher: FailingOnceEventPublisher

    @MockitoBean
    private lateinit var dlqMetrics: DLQMetrics

    @MockitoBean
    private lateinit var outboxPublishWaker: OutboxPublishWaker

    @MockitoBean
    private lateinit var paymentEventConsumer: PaymentEventConsumer

    @MockitoBean
    private lateinit var pointEventConsumer: PointEventConsumer

    @MockitoBean
    private lateinit var paymentService: PaymentService

    @MockitoBean
    private lateinit var paymentNotificationService: PaymentNotificationService

    @MockitoBean
    private lateinit var couponCommandService: CouponCommandService

    @MockitoBean
    private lateinit var pointCommandService: PointCommandService

    @MockitoBean
    private lateinit var refundPointsService: RefundPointsService

    @MockitoBean
    private lateinit var paymentMetrics: PaymentMetrics

    @MockitoBean
    private lateinit var pointEarnRateStrategy: PointEarnRateStrategy

    @MockitoBean
    private lateinit var orderSummaryQueryPort: OrderSummaryQueryPort

    @MockitoBean
    private lateinit var inventoryCommandPort: InventoryCommandPort

    @MockitoBean
    private lateinit var orderCommandPort: OrderCommandPort

    @MockitoBean
    private lateinit var productStatisticsPort: ProductStatisticsPort

    @BeforeEach
    fun setUp() {
        listOf(
            "dlq_messages", "outbox_events", "compensation_event_logs",
            "refund_event_log_steps", "refund_event_logs", "payments"
        ).forEach { jdbcTemplate.update("DELETE FROM $it") }
        eventPublisher.failOnceOn = null
    }

    @Test
    fun 진행_중인_결제의_취소_요청을_재처리하면_완료_기록과_함께_취소_실패_이벤트가_남는다() {
        savePayment(PaymentStatus.PENDING)
        saveDeadLetter(KafkaTopics.PAYMENT_COMPENSATION, PaymentConsumerGroups.PAYMENT_COMPENSATION, cancellationRequested())

        repeat(2) { runDeadLetterRound() }

        assertThat(listOf(deadLetterStatus(), compensationStatus(CANCELLATION_EVENT_ID))).containsExactly("PROCESSED", "COMPLETED")
        assertThat(outboxEvents("PaymentCancellationFailed")).hasSize(1)
    }

    @Test
    fun 취소_요청_재처리가_결제_잠금을_기다리는_사이_결제가_취소되면_다시_취소하지_않고_완료만_알린다() {
        val paymentId = savePayment(PaymentStatus.SUCCESS)
        saveDeadLetter(KafkaTopics.PAYMENT_COMPENSATION, PaymentConsumerGroups.PAYMENT_COMPENSATION, cancellationRequested())

        replayWhilePaymentLocked(paymentId, "payments") { paymentCommandService.cancelPaymentInternal(paymentId) }

        assertThat(outboxEvents("PaymentCancelled")).hasSize(1)
        assertThat(outboxEvents("PaymentCancellationCompleted")).hasSize(1)
        assertThat(deadLetterStatus()).isEqualTo("PROCESSED")
    }

    @Test
    fun 취소_요청_재처리가_결제_잠금을_기다리는_사이_부분_환불이_끝나면_남은_금액만_멤버십에서_되돌린다() {
        val paymentId = savePayment(PaymentStatus.SUCCESS)
        val log = saveRefundEventLog()
        saveDeadLetter(KafkaTopics.PAYMENT_COMPENSATION, PaymentConsumerGroups.PAYMENT_COMPENSATION, cancellationRequested())

        replayWhilePaymentLocked(paymentId, "payments") { refundLocalOperationService.execute(refundEvent(paymentId), log) }

        val reverted = outboxEvents("MembershipRevertRequested").associate {
            it["reason"].asText() to it["amount"].decimalValue().toInt()
        }
        assertThat(reverted).isEqualTo(mapOf("REFUND" to 30000, "CANCEL" to 59000))
    }

    @Test
    fun 결제_id_없는_역보상_재처리가_결제_잠금을_기다리는_사이_결제가_취소되면_다시_취소하지_않는다() {
        val paymentId = savePayment(PaymentStatus.SUCCESS)
        saveDeadLetter(
            KafkaTopics.PAYMENT_REVERSAL, PaymentConsumerGroups.PAYMENT_COMPENSATION,
            """{"eventType":"PaymentReversalRequested","eventId":"reversal-1437","orderId":$ORDER_ID,"userId":$USER_ID}"""
        )

        replayWhilePaymentLocked(paymentId, "payments") { paymentCommandService.cancelPaymentInternal(paymentId) }

        assertThat(outboxEvents("PaymentCancelled")).hasSize(1)
        assertThat(deadLetterStatus()).isEqualTo("PROCESSED")
    }

    @Test
    fun 환불_완료_재처리가_기다리는_사이_같은_이벤트가_처리되면_환불_금액을_한_번만_더한다() {
        val paymentId = savePayment(PaymentStatus.SUCCESS)
        val log = saveRefundEventLog()
        saveDeadLetter(
            KafkaTopics.REFUND_COMPLETION, PaymentConsumerGroups.REFUND_COMPLETION,
            """
            {"eventType":"RefundCompleted","eventId":"$REFUND_EVENT_ID","refundId":1,"orderId":$ORDER_ID,"paymentId":$paymentId,
             "buyerId":$USER_ID,"refundAmount":"30000","pointRefundAmount":"0","isFullRefund":false,"couponId":null,"items":[]}
            """.trimIndent()
        )

        replayWhilePaymentLocked(paymentId, "refund_event_logs") {
            refundLocalOperationService.execute(refundEvent(paymentId), log)
        }

        assertThat(refundedAmount(paymentId)).isEqualByComparingTo("30000")
        assertThat(deadLetterStatus()).isEqualTo("PROCESSED")
    }

    @Test
    fun 결제만_취소하고_결과_이벤트에서_실패한_재처리는_다음_차례가_이어받아_결과를_한_번_알린다() {
        val paymentId = savePayment(PaymentStatus.SUCCESS)
        saveDeadLetter(KafkaTopics.PAYMENT_COMPENSATION, PaymentConsumerGroups.PAYMENT_COMPENSATION, cancellationRequested())
        eventPublisher.failOnceOn = "PaymentCancellationCompleted"

        runDeadLetterRound()

        assertThat(listOf(paymentStatus(paymentId), deadLetterStatus(), compensationStatus(CANCELLATION_EVENT_ID)))
            .containsExactly("CANCELLED", "PENDING", "PENDING")

        runDeadLetterRound()

        assertThat(listOf(deadLetterStatus(), compensationStatus(CANCELLATION_EVENT_ID))).containsExactly("PROCESSED", "COMPLETED")
        assertThat(outboxEvents("PaymentCancelled")).hasSize(1)
        assertThat(outboxEvents("PaymentCancellationCompleted")).hasSize(1)
    }

    private fun replayWhilePaymentLocked(paymentId: Long, waitTable: String, first: () -> Unit) {
        val enteredAt = AtomicLong()
        val round = TransactionTemplate(transactionManager).execute {
            refundEventLogRepository.lockIdByEventId(REFUND_EVENT_ID)
            paymentRepository.findByIdForUpdate(paymentId)
            val pending = executor.submit {
                enteredAt.set(System.currentTimeMillis())
                runDeadLetterRound()
            }
            awaitLockWait(pending, enteredAt, "DLQ 재처리", waitTable)
            first()
            pending
        }!!
        round.get(20, TimeUnit.SECONDS)
    }

    private fun runDeadLetterRound() {
        jdbcTemplate.update("UPDATE dlq_messages SET next_retry_at = 0")
        DLQScheduler(dlqMessageRepository, dlqCommandService).autoRetryPendingMessages()
    }

    private fun saveDeadLetter(topic: String, group: String, message: String) {
        dlqCommandService.saveDLQMessage(
            DeadLetterMessage(
                originalTopic = topic,
                originalPartition = 0,
                originalOffset = 1L,
                originalKey = "$ORDER_ID",
                originalValue = message,
                exception = "Listener failed",
                timestamp = System.currentTimeMillis(),
                consumerGroup = group
            )
        )
    }

    private fun savePayment(status: PaymentStatus): Long {
        val payment = Payment.create(
            orderId = ORDER_ID, userId = USER_ID, amount = BigDecimal("89000"), method = PaymentMethod.CREDIT_CARD
        )
        if (status != PaymentStatus.PENDING) {
            payment.updateStatus(status, transactionId = "tx-1437", completedAt = LocalDateTime.now())
        }
        return paymentRepository.save(payment).id!!
    }

    private fun saveRefundEventLog(): RefundEventLog {
        refundEventLogRepository.save(
            RefundEventLog(eventId = REFUND_EVENT_ID, eventType = "REFUND_COMPLETED", refundId = 1L, orderId = ORDER_ID)
        )
        return refundEventLogRepository.findByEventIdWithSteps(REFUND_EVENT_ID)!!
    }

    private fun refundEvent(paymentId: Long) = RefundCompletedEvent(
        eventId = REFUND_EVENT_ID,
        refundId = 1L,
        orderId = ORDER_ID,
        paymentId = paymentId,
        buyerId = USER_ID,
        refundAmount = BigDecimal("30000"),
        pointRefundAmount = BigDecimal.ZERO,
        isFullRefund = false,
        couponId = null,
        items = emptyList()
    )

    private fun cancellationRequested(): String =
        """{"eventType":"PaymentCancellationRequested","eventId":"$CANCELLATION_EVENT_ID","orderId":$ORDER_ID}"""

    private fun outboxEvents(eventType: String) =
        jdbcTemplate.queryForList("SELECT event_data FROM outbox_events WHERE event_type = ?", String::class.java, eventType)
            .map { jacksonObjectMapper().readTree(it) }

    private fun deadLetterStatus(): String? =
        jdbcTemplate.queryForObject("SELECT status FROM dlq_messages", String::class.java)

    private fun compensationStatus(eventId: String): String? =
        jdbcTemplate.queryForObject("SELECT status FROM compensation_event_logs WHERE event_id = ?", String::class.java, eventId)

    private fun paymentStatus(paymentId: Long): String? =
        jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String::class.java, paymentId)

    private fun refundedAmount(paymentId: Long): BigDecimal? =
        jdbcTemplate.queryForObject("SELECT refunded_amount FROM payments WHERE id = ?", BigDecimal::class.java, paymentId)

    class FailingOnceEventPublisher(private val delegate: TransactionalEventPublisher) : TransactionalEventPublisher {

        @Volatile
        var failOnceOn: String? = null

        override fun publishEvent(
            aggregateType: String,
            aggregateId: String,
            eventType: String,
            eventData: Any,
            topic: String,
            partitionKey: String?
        ) {
            if (eventType == failOnceOn) {
                failOnceOn = null
                throw IllegalStateException("이벤트 저장 실패")
            }
            delegate.publishEvent(aggregateType, aggregateId, eventType, eventData, topic, partitionKey)
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun objectMapper(): ObjectMapper = jacksonObjectMapper().findAndRegisterModules()

        @Bean
        fun transactionalEventPublisher(writer: OutboxEventWriter): FailingOnceEventPublisher =
            FailingOnceEventPublisher(TransactionalEventPublisherImpl(writer))
    }

    companion object {
        private const val USER_ID = 1437L
        private const val ORDER_ID = 14370L
        private const val CANCELLATION_EVENT_ID = "cancel-requested-1437"
        private const val REFUND_EVENT_ID = "refund-completed-1437"
    }
}
