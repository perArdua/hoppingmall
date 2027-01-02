package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.OrderStockReservation
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.confirmedStockWindow
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.SliceImpl
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("취소된 주문의 이유와 구매자에게 보내는 알림")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderCancelReasonTest {

    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val sagaEventLogRepository: SagaEventLogRepository = mock()
    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val paymentQueryPort: PaymentQueryPort = mock()
    private val transactionTemplate: TransactionTemplate = mock()

    private val responseMapper = ObjectMapper()
        .registerKotlinModule()
        .registerModule(JavaTimeModule())
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val published = mutableListOf<Published>()
    private var openTransactions = 0

    private val publisher = object : TransactionalEventPublisher {
        override fun publishEvent(
            aggregateType: String, aggregateId: String, eventType: String, eventData: Any, topic: String, partitionKey: String?
        ) {
            @Suppress("UNCHECKED_CAST")
            published.add(Published(eventType, eventData as Map<String, Any?>, topic, partitionKey, openTransactions > 0))
        }
    }

    private val sagaConsumer = OrderSagaConsumer(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort, mock(), mock(), publisher,
        ObjectMapper(), KafkaEventMapper(jacksonObjectMapper()), transactionTemplate, mock(), paymentReturnRecorder = mock()
    )

    private val resultConsumer = OrderCancellationResultConsumer(
        orderRepository, sagaEventLogRepository, mock(), mock(), publisher, ObjectMapper(), transactionTemplate,
        paymentQueryPort, paymentReturnRecorder = mock()
    )

    private val cancellation = OrderCancellation(
        orderRepository, orderItemRepository, mock(), mock(), mock(), publisher, mock(), transactionTemplate, mock()
    )

    private val orderTimeoutScheduler = OrderTimeoutScheduler(
        orderRepository,
        OrderCommandServiceImpl(
            orderRepository, orderItemRepository, mock(), inventoryCommandPort, mock(), transactionTemplate, mock(), mock(),
            OrderStockReservation(inventoryCommandPort), cancellation, OrderCreationCheck(mock(), mock())
        ),
        paymentQueryPort, mock(), mock(), publisher, transactionTemplate
    )

    private val sagaTimeoutScheduler = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository, paymentQueryPort, publisher, transactionTemplate, mock(), mock(), mock(),
        paymentReturnRecorder = mock()
    )

    @BeforeEach
    fun setUp() {
        whenever(transactionTemplate.execute(any<TransactionCallback<Any>>())).thenAnswer { invocation ->
            openTransactions++
            try {
                invocation.getArgument<TransactionCallback<Any?>>(0).doInTransaction(mock())
            } finally {
                openTransactions--
            }
        }
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(
            listOf(
                OrderItem.create(
                    orderId = ORDER_ID, sellerId = 2L, productId = 3L, productName = "상품A",
                    productPrice = BigDecimal("50000"), quantity = 1, reservationId = "rsv-1"
                ).also { ReflectionTestUtils.setField(it, "id", 1L) }
            )
        )
    }

    @Test
    fun 재고_확정이_거절되면_이유를_주문에_적고_취소하는_트랜잭션에서_알림을_한_건_보낸다() {
        val order = given(OrderStatus.PAYING)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(false)

        sagaConsumer.handlePaymentCompleted(
            """{"paymentId":900,"orderId":$ORDER_ID,"userId":$BUYER_ID,"amount":50000,"pointAmount":0,"transactionId":"txn-1"}"""
        )

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        assertThat(detailOf(order)).isEqualTo("STOCK_REFUSED|$STOCK_REFUSED_TEXT")
        assertOneNotification(STOCK_REFUSED_TEXT)
    }

    @Test
    fun 재고를_확인하지_못한_채_기한이_지나면_이유를_주문에_적고_취소하는_트랜잭션에서_알림을_한_건_보낸다() {
        val order = given(OrderStatus.PAID)
        val saga = SagaEventLog(
            eventId = "payment-completed-txn-1", eventType = "PAYMENT_COMPLETED", orderId = ORDER_ID, paymentId = 900L,
            paymentAmount = BigDecimal("50000"), createdAt = LocalDateTime.now().minusDays(1)
        ).apply {
            id = 1L
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        }
        whenever(sagaEventLogRepository.findTimedOutSagas(any(), any())).thenReturn(listOf(saga))
        whenever(sagaEventLogRepository.findById(1L)).thenReturn(Optional.of(saga))

        repeat(2) { sagaTimeoutScheduler.checkTimedOutSagas() }

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        assertThat(detailOf(order)).isEqualTo("STOCK_CONFIRM_TIMED_OUT|$STOCK_CONFIRM_TIMED_OUT_TEXT")
        assertOneNotification(STOCK_CONFIRM_TIMED_OUT_TEXT)
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["CREATED", "PAYING"])
    fun 구매자가_결제_전에_취소하면_그_이유를_적고_order는_알림을_보내지_않는다(status: OrderStatus) {
        val order = given(status)

        val response = responseMapper.valueToTree<JsonNode>(cancellation.cancelOrder(BUYER_ID, ORDER_ID))

        assertThat(response.path("cancel_reason").asText()).isEqualTo("BUYER_BEFORE_PAYMENT")
        assertCancelledQuietly(order, "BUYER_BEFORE_PAYMENT")
    }

    @Test
    fun 결제_대기_시간이_지나_취소되면_구매자가_취소한_것으로_적지_않고_order는_알림을_보내지_않는다() {
        val order = given(OrderStatus.PAYING)

        orderTimeoutScheduler.checkTimedOutOrders()

        assertCancelledQuietly(order, "PAYMENT_TIME_EXPIRED")
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["CANCEL_REQUESTED", "CANCEL_FAILED"])
    fun 구매자가_결제_뒤에_한_취소가_취소_완료_이벤트로_끝나면_구매자_요청으로_적는다(status: OrderStatus) {
        val order = given(status)

        resultConsumer.handleCancellationResult(
            """{"eventType":"PaymentCancellationCompleted","eventId":"done-1","orderId":$ORDER_ID,"paymentId":900}"""
        )

        assertCancelledQuietly(order, "BUYER_AFTER_PAYMENT")
    }

    @Test
    fun 취소_실패_이벤트가_왔지만_결제가_이미_취소돼_있으면_구매자_요청으로_적는다() {
        val order = given(OrderStatus.CANCEL_REQUESTED)
        givenPaymentCancelled()

        resultConsumer.handleCancellationResult(
            """{"eventType":"PaymentCancellationFailed","eventId":"failed-1","orderId":$ORDER_ID,"reason":"오류"}"""
        )

        assertCancelledQuietly(order, "BUYER_AFTER_PAYMENT")
    }

    @Test
    fun 취소_요청이_오래돼_결제_상태로_마무리하면_구매자_요청으로_적는다() {
        val order = given(OrderStatus.CANCEL_REQUESTED)
        givenPaymentCancelled()

        orderTimeoutScheduler.checkTimedOutOrders()

        assertCancelledQuietly(order, "BUYER_AFTER_PAYMENT")
    }

    @ParameterizedTest
    @CsvSource(
        "PAYING, PaymentFailed, PAYMENT_FAILED",
        "CREATED, PaymentCancelled, PAYMENT_CANCELLED",
        "PAYING, PaymentCancelled, PAYMENT_CANCELLED",
        "PAID, PaymentCancelled, PAYMENT_CANCELLED",
        "CANCEL_FAILED, PaymentCancelled, BUYER_AFTER_PAYMENT",
        "PAYING, SomethingElse, UNKNOWN"
    )
    fun 결제_쪽_이벤트로_취소되면_order가_아는_만큼만_적는다(status: OrderStatus, eventType: String, expected: String) {
        val order = given(status)

        sagaConsumer.handlePaymentCompensation("""{"eventType":"$eventType","eventId":"comp-1","orderId":$ORDER_ID}""")

        assertCancelledQuietly(order, expected)
    }

    @Test
    fun 취소되지_않은_주문은_상세와_목록에서_이유와_문구가_모두_비어_있다() {
        val order = given(OrderStatus.CANCEL_REQUESTED)

        listOf(detailJson(order), listJson(order)).forEach { json ->
            assertThat(json.has("cancel_reason") && json.path("cancel_reason").isNull).isTrue()
            assertThat(json.has("cancel_reason_message") && json.path("cancel_reason_message").isNull).isTrue()
        }
    }

    private fun assertCancelledQuietly(order: Order, reason: String) {
        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        assertThat(detailOf(order)).startsWith("$reason|").doesNotEndWith("|")
        assertThat(published.filter { it.topic == KafkaTopics.NOTIFICATION }).isEmpty()
    }

    private fun assertOneNotification(text: String) {
        assertThat(published.filter { it.topic == KafkaTopics.NOTIFICATION }).containsExactly(
            Published(
                eventType = "OrderCancelledNotificationRequested",
                data = mapOf(
                    "eventType" to "OrderCancelledNotificationRequested",
                    "eventId" to "order-cancelled-$ORDER_ID",
                    "userId" to BUYER_ID,
                    "type" to "ORDER_CANCELLED",
                    "title" to "주문이 취소되었습니다",
                    "content" to "주문번호 $ORDER_ID: $text",
                    "metadata" to "{\"orderId\":$ORDER_ID}"
                ),
                topic = KafkaTopics.NOTIFICATION,
                partitionKey = BUYER_ID.toString(),
                inTransaction = true
            )
        )
    }

    private fun detailOf(order: Order): String {
        val fields = listOf(detailJson(order), listJson(order)).map {
            "${it.path("cancel_reason").asText()}|${it.path("cancel_reason_message").asText()}"
        }
        assertThat(fields[1]).`as`("목록과 상세가 같은 값을 준다").isEqualTo(fields[0])
        return fields[0]
    }

    private fun detailJson(order: Order): JsonNode =
        responseMapper.valueToTree(queryService().getOrder(order.id!!, BUYER_ID))

    private fun listJson(order: Order): JsonNode {
        val page = PageRequest.of(0, 10)
        whenever(orderRepository.findByBuyerId(BUYER_ID, page)).thenReturn(SliceImpl(listOf(order), page, false))
        return responseMapper.valueToTree(queryService().getMyOrders(BUYER_ID, page).content.single())
    }

    private fun queryService() = OrderQueryServiceImpl(orderRepository, orderItemRepository, confirmedStockWindow(), mock<ShippingRepository>())

    private fun given(status: OrderStatus): Order {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        PATHS.getValue(status).forEach { order.updateStatus(it) }
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(orderRepository.findByStatusAndUpdatedAtBefore(eq(status), any(), any())).thenReturn(listOf(order))
        return order
    }

    private fun givenPaymentCancelled() {
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).thenReturn(
            PaymentInfo(
                id = 900L, orderId = ORDER_ID, amount = BigDecimal("50000"), pointAmount = BigDecimal.ZERO,
                couponId = null, status = "CANCELLED"
            )
        )
    }

    private data class Published(
        val eventType: String,
        val data: Map<String, Any?>,
        val topic: String,
        val partitionKey: String?,
        val inTransaction: Boolean
    )

    companion object {
        private const val ORDER_ID = 1003L
        private const val BUYER_ID = 10L
        private const val STOCK_REFUSED_TEXT =
            "상품 재고를 확보하지 못해 저희가 주문을 취소했습니다. 고객님이 취소하신 것이 아니며, 결제하신 금액은 결제 취소로 돌려드립니다."
        private const val STOCK_CONFIRM_TIMED_OUT_TEXT =
            "상품 재고를 정해진 시간 안에 확인하지 못해 저희가 주문을 취소했습니다. 고객님이 취소하신 것이 아니며, 결제하신 금액은 결제 취소로 돌려드립니다."
        private val PATHS = mapOf(
            OrderStatus.CREATED to emptyList(),
            OrderStatus.PAYING to listOf(OrderStatus.PAYING),
            OrderStatus.PAID to listOf(OrderStatus.PAYING, OrderStatus.PAID),
            OrderStatus.CANCEL_REQUESTED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED),
            OrderStatus.CANCEL_FAILED to listOf(
                OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED
            )
        )
    }
}
