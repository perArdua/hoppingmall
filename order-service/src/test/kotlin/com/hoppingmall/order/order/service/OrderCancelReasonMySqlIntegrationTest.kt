package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentCancelAnswerServer
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import com.hoppingmall.order.support.confirmedStockWindow
import com.hoppingmall.outbox.repository.OutboxEventRepository
import com.hoppingmall.outbox.service.OutboxEventWriter
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.invocation.InvocationOnMock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.PageRequest
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@DisplayName("취소 이유를 주문에 남기고 시스템이 취소한 결제 완료 주문만 알리는 MySQL 통합 테스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderCancelReasonMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var outboxEventRepository: OutboxEventRepository

    private val responseMapper = ObjectMapper()
        .registerKotlinModule()
        .registerModule(JavaTimeModule())
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    @BeforeEach
    fun writeEventsToOutbox() {
        jdbcTemplate.update("DELETE FROM outbox_events")
        publishBy { writeToOutbox(it) }
    }

    @Test
    fun 재고_확정이_거절된_주문은_돈을_돌려주는_두_길이_모두_지나가도_이유가_남고_알림은_한_건이다() {
        val orderId = refuseStock()

        runPaymentReturnWhenDue()
        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))

        assertThat(paymentServer.received).containsExactly(orderId)
        assertThat(seenByBuyer(orderId)).isEqualTo(
            SeenByBuyer("CANCELLED", "STOCK_REFUSED", listOf("$BUYER_ID|ORDER_CANCELLED|order-cancelled-$orderId|주문이 취소되었습니다"))
        )
    }

    @Test
    fun 같은_결제_완료_이벤트가_다시_와도_처리_기록이_지워진_뒤에_와도_알림은_한_건이다() {
        val orderId = refuseStock()

        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
        jdbcTemplate.update("DELETE FROM saga_event_log_steps")
        jdbcTemplate.update("DELETE FROM saga_event_logs")
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))

        assertThat(notifications()).hasSize(1)
        assertThat(cancelReason(orderId)).isEqualTo("STOCK_REFUSED")
    }

    @Test
    fun 소비자와_다시_보내기가_동시에_거절을_받아도_알림은_한_건이다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        saveUnfinishedSaga(orderId)
        val event = PaymentCompletedEvent(
            paymentId = PAYMENT_ID, orderId = orderId, userId = BUYER_ID, amount = BigDecimal("50000"), transactionId = TRANSACTION_ID
        )

        runTwiceAtOnce { orderSagaConsumer.compensateFailedConfirmation("payment-completed-$TRANSACTION_ID", event) }

        assertThat(notifications()).hasSize(1)
        assertThat(cancelReason(orderId)).isEqualTo("STOCK_REFUSED")
    }

    @Test
    fun 기한이_지난_주문을_두_인스턴스가_동시에_취소해도_이유는_시간_초과이고_알림은_한_건이다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        saveUnfinishedSaga(orderId)

        runTwiceAtOnce { sagaTimeoutScheduler().checkTimedOutSagas() }

        assertThat(seenByBuyer(orderId)).isEqualTo(
            SeenByBuyer(
                "CANCELLED", "STOCK_CONFIRM_TIMED_OUT", listOf("$BUYER_ID|ORDER_CANCELLED|order-cancelled-$orderId|주문이 취소되었습니다")
            )
        )
    }

    @Test
    fun 취소가_되돌아가면_이유도_알림도_남지_않는다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        productServer.answerNext(Answer.NOT_CONFIRMED)
        publishBy {
            writeToOutbox(it)
            check(it.getArgument<String>(2) != "OrderCancelledNotificationRequested") { "알림을 적은 뒤 실패" }
        }

        assertThatThrownBy { orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID)) }
            .isInstanceOf(IllegalStateException::class.java)

        assertThat(seenByBuyer(orderId)).isEqualTo(SeenByBuyer("PAID", null, emptyList()))
    }

    @Test
    fun 구매자가_취소하거나_결제_대기_시간이_지난_주문은_이유만_남기고_알리지_않는다() {
        val byBuyer = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        val expired = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_B, 2, "rsv-b"))
        ageOrder(expired)

        orderCommandService.cancelOrder(BUYER_ID, byBuyer)
        orderTimeoutScheduler.checkTimedOutOrders()

        assertThat(seenByBuyer(byBuyer)).isEqualTo(SeenByBuyer("CANCELLED", "BUYER_BEFORE_PAYMENT", emptyList()))
        assertThat(seenByBuyer(expired)).isEqualTo(SeenByBuyer("CANCELLED", "PAYMENT_TIME_EXPIRED", emptyList()))
    }

    @Test
    fun 열을_모르는_옛_인스턴스가_취소한_주문은_이유가_비어_있고_이미_적힌_이유는_옛_UPDATE가_지우지_않는다() {
        val cancelledByOld = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_B, 2, "rsv-b"))
        val cancelledByNew = refuseStock()

        listOf(cancelledByOld, cancelledByNew).forEach { jdbcTemplate.update(OLD_INSTANCE_UPDATE, it) }

        assertThat(seenByBuyer(cancelledByOld).copy(notifications = emptyList()))
            .isEqualTo(SeenByBuyer("CANCELLED", null, emptyList()))
        assertThat(detail(cancelledByOld).path("cancel_reason_message").isNull).isTrue()
        assertThat(cancelReason(cancelledByNew)).isEqualTo("STOCK_REFUSED")
    }

    private fun refuseStock(): Long {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        productServer.answerNext(Answer.NOT_CONFIRMED)
        paymentServer.answers(PaymentCancelAnswerServer.cancelled())
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
        return orderId
    }

    private fun seenByBuyer(orderId: Long): SeenByBuyer {
        val detail = detail(orderId)
        val listed = OrderQueryServiceImpl(orderRepository, orderItemRepository, confirmedStockWindow(), shippingRepository).getMyOrders(BUYER_ID, PageRequest.of(0, 20))
            .content.single { it.id == orderId }
        assertThat(responseMapper.valueToTree<JsonNode>(listed).path("cancel_reason")).isEqualTo(detail.path("cancel_reason"))
        return SeenByBuyer(detail.path("status").asText(), detail.path("cancel_reason").textValue(), notifications())
    }

    private fun detail(orderId: Long): JsonNode =
        responseMapper.valueToTree(OrderQueryServiceImpl(orderRepository, orderItemRepository, confirmedStockWindow(), shippingRepository).getOrder(orderId, BUYER_ID))

    private fun cancelReason(orderId: Long): String? =
        jdbcTemplate.queryForObject("SELECT cancel_reason FROM orders WHERE id = ?", String::class.java, orderId)

    private fun notifications(): List<String> =
        jdbcTemplate.query("SELECT partition_key, event_data FROM outbox_events WHERE topic = 'notification' ORDER BY id") { rs, _ ->
            val data = responseMapper.readTree(rs.getString("event_data"))
            listOf(rs.getString("partition_key"), data["type"].asText(), data["eventId"].asText(), data["title"].asText())
                .joinToString("|")
        }

    private fun publishBy(answer: (InvocationOnMock) -> Unit) {
        doAnswer { answer(it) }
            .whenever(transactionalEventPublisher).publishEvent(any(), any(), any(), any(), any(), anyOrNull())
    }

    private fun writeToOutbox(call: InvocationOnMock) {
        OutboxEventWriter(outboxEventRepository, jacksonObjectMapper(), mock()).saveEvent(
            aggregateType = call.getArgument(0), aggregateId = call.getArgument(1), eventType = call.getArgument(2),
            eventData = call.getArgument(3), topic = call.getArgument(4), partitionKey = call.getArgument(5)
        )
    }

    private fun runTwiceAtOnce(action: () -> Unit) {
        val start = CountDownLatch(1)
        val runs = List(2) {
            executor.submit {
                start.await()
                action()
            }
        }
        start.countDown()
        runs.forEach { it.get(30, TimeUnit.SECONDS) }
    }

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository, paymentQueryPort, transactionalEventPublisher,
        TransactionTemplate(transactionManager), sagaCompensationMetrics, stockRestorationRecorder, stockRestorationDelivery,
        paymentReturnRecorder = paymentReturnRecorder
    )

    private fun saveUnfinishedSaga(orderId: Long) {
        val log = SagaEventLog(
            eventId = "payment-completed-$TRANSACTION_ID", eventType = "PAYMENT_COMPLETED", orderId = orderId,
            paymentId = PAYMENT_ID, paymentAmount = BigDecimal("50000"), createdAt = LocalDateTime.now().minusDays(1)
        )
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        sagaEventLogRepository.save(log)
    }

    private data class SeenByBuyer(val status: String, val reason: String?, val notifications: List<String>)

    companion object {
        private const val TRANSACTION_ID = "txn-cancel-reason"
        private const val OLD_INSTANCE_UPDATE =
            "UPDATE orders SET status = 'CANCELLED', cancel_retry_count = 0, delivered_at = NULL, updated_at = NOW(6), " +
                "deleted_at = NULL WHERE id = ?"
    }
}
