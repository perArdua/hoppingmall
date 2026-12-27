package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.payment.service.PaymentNotificationService
import com.hoppingmall.payment.payment.service.RefundPointsService
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.port.CalleeOutcome
import com.hoppingmall.payment.port.CalleeOutcome.Done
import com.hoppingmall.payment.port.CalleeOutcome.Refused
import com.hoppingmall.payment.port.CommandCallee
import com.hoppingmall.payment.port.CommandKind
import com.hoppingmall.payment.port.ReceivedCommand
import com.hoppingmall.payment.port.Refusal
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Import
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(RefundCompletionConsumer::class, RefundLocalOperationService::class)
@DirtiesContext
abstract class RefundCommandCallerContract : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var consumer: RefundCompletionConsumer

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @Autowired
    @Qualifier("productCallee")
    private lateinit var product: CommandCallee

    @Autowired
    @Qualifier("orderCallee")
    private lateinit var order: CommandCallee

    @MockitoBean
    private lateinit var pointCommandService: PointCommandService

    @MockitoBean
    private lateinit var couponCommandService: CouponCommandService

    @MockitoBean
    private lateinit var refundPointsService: RefundPointsService

    @MockitoBean
    private lateinit var paymentEventService: PaymentEventService

    @MockitoBean
    private lateinit var paymentNotificationService: PaymentNotificationService

    enum class ProductProblem(val outcome: CalleeOutcome) {
        INVENTORY_NOT_FOUND(Refused(Refusal.INVENTORY_NOT_FOUND)),
        MALFORMED_REQUEST_KEY(Refused(Refusal.MALFORMED_REQUEST_KEY)),
        BUSY(Refused(Refusal.BUSY)),
        FAILED(CalleeOutcome.Failed),
        CONNECTION_LOST(CalleeOutcome.ConnectionLost)
    }

    enum class OrderProblem(val outcome: CalleeOutcome) {
        ORDER_NOT_FOUND(Refused(Refusal.ORDER_NOT_FOUND)),
        REFUND_NOT_COMPLETED(Refused(Refusal.REFUND_NOT_COMPLETED)),
        ORDER_NOT_CLOSABLE(Refused(Refusal.ORDER_NOT_CLOSABLE)),
        FAILED(CalleeOutcome.Failed),
        CONNECTION_LOST(CalleeOutcome.ConnectionLost)
    }

    @BeforeEach
    fun forgetEarlierCalls() {
        listOf("refund_event_log_steps", "refund_event_logs", "payments").forEach { jdbcTemplate.update("DELETE FROM $it") }
        forgetCallees()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @AfterEach
    fun forgetCallees() {
        product.forgetEverything()
        order.forgetEverything()
    }

    @Test
    fun 전체_환불은_항목마다_재고와_통계를_한_번씩_보낸_뒤_주문을_닫고_다시_와도_아무것도_보내지_않는다() {
        val message = refundMessage(full = true)

        consumer.handleRefundCompletionEvent(message)
        consumer.handleRefundCompletionEvent(message)

        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, STATS_1, STATS_2)
        assertThat(product.received.filter { it.kind == CommandKind.ADD_REFUND_STATS }.map { it.productPrice?.toInt() })
            .containsExactly(12_000, null)
        assertThat(sentToOrder()).containsExactly(ORDER_ID)
        assertThat(finishedSteps()).contains(
            RefundEventLog.INVENTORY_RESTORED, RefundEventLog.STATS_UPDATED, RefundEventLog.ORDER_CANCELLED
        )
    }

    @Test
    fun 부분_환불은_재고와_통계만_보내고_주문은_닫지_않는다() {
        consumer.handleRefundCompletionEvent(refundMessage(full = false))

        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, STATS_1, STATS_2)
        assertThat(sentToOrder()).isEmpty()
        assertThat(finishedSteps()).contains(RefundEventLog.ORDER_CANCELLED)
    }

    @ParameterizedTest
    @EnumSource(ProductProblem::class)
    fun 두_번째_재고_증가가_안_되면_뒤의_명령을_보내지_않고_다시_온_이벤트가_같은_키로_거기서부터_잇는다(problem: ProductProblem) {
        val message = refundMessage(full = true)
        product.willAnswer(CommandKind.INCREASE_STOCK, Done, problem.outcome, Done)

        assertEventIsNotFinished(message)
        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2)
        assertThat(sentToOrder()).isEmpty()
        assertThat(finishedSteps()).doesNotContain(RefundEventLog.INVENTORY_RESTORED)

        consumer.handleRefundCompletionEvent(message)
        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, INCREASE_2, STATS_1, STATS_2)
        assertThat(sentToOrder()).containsExactly(ORDER_ID)
    }

    @ParameterizedTest
    @EnumSource(ProductProblem::class)
    fun 두_번째_통계가_안_되면_주문을_닫지_않고_다시_온_이벤트가_같은_키로_거기서부터_잇는다(problem: ProductProblem) {
        val message = refundMessage(full = true)
        product.willAnswer(CommandKind.ADD_REFUND_STATS, Done, problem.outcome, Done)

        assertEventIsNotFinished(message)
        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, STATS_1, STATS_2)
        assertThat(sentToOrder()).isEmpty()
        assertThat(finishedSteps()).contains(RefundEventLog.INVENTORY_RESTORED).doesNotContain(RefundEventLog.STATS_UPDATED)

        consumer.handleRefundCompletionEvent(message)
        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, STATS_1, STATS_2, STATS_2)
        assertThat(sentToOrder()).containsExactly(ORDER_ID)
    }

    @ParameterizedTest
    @EnumSource(OrderProblem::class)
    fun 주문을_닫지_못하면_끝난_것으로_치지_않고_다시_온_이벤트가_주문_닫기만_다시_보낸다(problem: OrderProblem) {
        val message = refundMessage(full = true)
        order.willAnswer(CommandKind.CLOSE_ORDER, problem.outcome, Done)

        assertEventIsNotFinished(message)
        assertThat(finishedSteps()).contains(RefundEventLog.STATS_UPDATED).doesNotContain(RefundEventLog.ORDER_CANCELLED)

        consumer.handleRefundCompletionEvent(message)
        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, STATS_1, STATS_2)
        assertThat(sentToOrder()).containsExactly(ORDER_ID, ORDER_ID)
        assertThat(finishedSteps()).contains(RefundEventLog.ORDER_CANCELLED)
    }

    @ParameterizedTest
    @EnumSource(Blocked::class)
    fun 서킷이_열려_있으면_그_명령에서_멈추고_닫힌_뒤에_다시_온_이벤트가_잇는다(blocked: Blocked) {
        val message = refundMessage(full = true)
        circuitBreakerRegistry.circuitBreaker(blocked.breakerName).transitionToOpenState()

        assertEventIsNotFinished(message)
        assertThat(sentToProduct()).containsExactlyElementsOf(blocked.sentBefore)
        assertThat(sentToOrder()).isEmpty()

        circuitBreakerRegistry.circuitBreaker(blocked.breakerName).reset()
        consumer.handleRefundCompletionEvent(message)
        assertThat(sentToProduct()).containsExactly(INCREASE_1, INCREASE_2, STATS_1, STATS_2)
        assertThat(sentToOrder()).containsExactly(ORDER_ID)
    }

    enum class Blocked(val breakerName: String, val sentBefore: List<Sent>) {
        INCREASE("inventory-command", emptyList()),
        STATS("product-statistics-command", listOf(INCREASE_1, INCREASE_2)),
        CLOSE_ORDER("order-command", listOf(INCREASE_1, INCREASE_2, STATS_1, STATS_2))
    }

    data class Sent(val kind: CommandKind, val productId: Long, val quantity: Long?, val requestKey: String?)

    private fun assertEventIsNotFinished(message: String) {
        assertThat(catchThrowable { consumer.handleRefundCompletionEvent(message) }).isNotNull()
    }

    private fun sentToProduct(): List<Sent> = product.received.map { it.toSent() }

    private fun sentToOrder(): List<Long> = order.received.map { it.targetId }

    private fun ReceivedCommand.toSent() = Sent(kind, targetId, quantity, requestKey)

    private fun finishedSteps(): List<String> =
        jdbcTemplate.queryForList("SELECT step FROM refund_event_log_steps", String::class.java)

    private fun refundMessage(full: Boolean): String {
        val payment = Payment.create(
            orderId = ORDER_ID, userId = USER_ID, amount = BigDecimal("50000"), method = PaymentMethod.CREDIT_CARD
        )
        payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-commands", completedAt = LocalDateTime.now())
        val paymentId = paymentRepository.save(payment).id!!
        return """
            {"eventType":"RefundCompleted","eventId":"refund-completed-1","refundId":1,"orderId":$ORDER_ID,"paymentId":$paymentId,
             "buyerId":$USER_ID,"refundAmount":"20000","pointRefundAmount":"0","isFullRefund":$full,"couponId":null,"items":[
             {"productId":101,"quantity":3,"refundPrice":"10000","orderItemId":11,"productPrice":"12000"},
             {"productId":102,"quantity":2,"refundPrice":"10000"}]}
        """.trimIndent()
    }

    companion object {
        private const val USER_ID = 300L
        private const val ORDER_ID = 100L
        private val INCREASE_1 = Sent(CommandKind.INCREASE_STOCK, 101L, 3, "refund-1-item-11")
        private val INCREASE_2 = Sent(CommandKind.INCREASE_STOCK, 102L, 2, "refund-1-line-1")
        private val STATS_1 = Sent(CommandKind.ADD_REFUND_STATS, 101L, 3, "refund-1-item-11-stat")
        private val STATS_2 = Sent(CommandKind.ADD_REFUND_STATS, 102L, 2, "refund-1-line-1-stat")
    }
}
