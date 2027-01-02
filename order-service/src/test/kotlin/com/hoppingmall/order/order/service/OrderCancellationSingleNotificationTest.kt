package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.support.pendingStockRestorations
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.Optional

@DisplayName("결제 취소로 끝난 주문 취소의 알림은 결제 쪽 한 번")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OrderCancellationSingleNotificationTest {

    @Mock
    private lateinit var orderRepository: OrderRepository

    @Mock
    private lateinit var orderItemRepository: OrderItemRepository

    @Mock
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Mock
    private lateinit var inventoryCommandPort: InventoryCommandPort

    @Mock
    private lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @Mock
    private lateinit var transactionTemplate: TransactionTemplate

    @Mock
    private lateinit var paymentQueryPort: PaymentQueryPort

    private val objectMapper = ObjectMapper()

    private val logs = mutableMapOf<String, SagaEventLog>()

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(transactionTemplate.execute(any<TransactionCallback<Any>>())).thenAnswer { invocation ->
            invocation.getArgument<TransactionCallback<Any>>(0).doInTransaction(mock())
        }
        Mockito.lenient().`when`(sagaEventLogRepository.findByEventId(any())).thenAnswer { logs[it.arguments[0] as String] }
        Mockito.lenient().`when`(sagaEventLogRepository.save(any<SagaEventLog>())).thenAnswer {
            val log = it.arguments[0] as SagaEventLog
            logs[log.eventId] = log
            log
        }
        Mockito.lenient().`when`(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(
            listOf(
                OrderItem.create(
                    orderId = ORDER_ID, sellerId = 1L, productId = 10L, productName = "상품",
                    productPrice = BigDecimal("50000"), quantity = 1, reservationId = RESERVATION_ID
                )
            )
        )
    }

    @Test
    fun 구매자가_취소한_주문이_결제_취소_완료로_취소돼도_order는_알림을_따로_보내지_않는다() {
        val order = orderOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED)
        stubOrder(order)

        cancellationResultConsumer().handleCancellationResult(
            message("eventType" to "PaymentCancellationCompleted", "eventId" to "cancel-completed-1", "orderId" to ORDER_ID, "paymentId" to 1L)
        )

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verifyNoNotificationPublished()
    }

    @Test
    fun 결제가_이미_취소돼_취소_실패_이벤트를_취소_완료로_마무리해도_order는_알림을_따로_보내지_않는다() {
        val order = orderOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED)
        stubOrder(order)
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).thenReturn(payment("CANCELLED"))

        cancellationResultConsumer().handleCancellationResult(
            message("eventType" to "PaymentCancellationFailed", "eventId" to "cancel-failed-1", "orderId" to ORDER_ID, "reason" to "오류")
        )

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verifyNoNotificationPublished()
    }

    @Test
    fun 결제_완료_주문에_결제_취소_보상이_와서_취소돼도_order는_알림을_따로_보내지_않는다() {
        val order = orderOf(OrderStatus.PAYING, OrderStatus.PAID)
        stubOrder(order)
        val consumer = OrderSagaConsumer(
            sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort, mock(), StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort),
            transactionalEventPublisher, objectMapper, mock<KafkaEventMapper>(), transactionTemplate, mock<SagaCompensationMetrics>(), paymentReturnRecorder = mock()
        )

        consumer.handlePaymentCompensation(
            message(
                "eventType" to "PaymentCancelled", "eventId" to "payment-cancelled-1", "orderId" to ORDER_ID,
                "paymentId" to 1L, "userId" to BUYER_ID, "amount" to "50000.00"
            )
        )

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verifyNoNotificationPublished()
    }

    @Test
    fun 취소_요청_시간_초과에서_결제가_이미_취소돼_취소해도_order는_알림을_따로_보내지_않는다() {
        val order = orderOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED)
        stubOrder(order)
        whenever(orderRepository.findByStatusAndUpdatedAtBefore(eq(OrderStatus.PAYING), any(), any())).thenReturn(emptyList())
        whenever(orderRepository.findByStatusAndUpdatedAtBefore(eq(OrderStatus.CANCEL_REQUESTED), any(), any())).thenReturn(listOf(order))
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).thenReturn(payment("CANCELLED"))
        val scheduler = OrderTimeoutScheduler(
            orderRepository, mock<OrderCommandService>(), paymentQueryPort,
            mock(), StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort), transactionalEventPublisher, transactionTemplate
        )

        scheduler.checkTimedOutOrders()

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verifyNoNotificationPublished()
    }

    private fun verifyNoNotificationPublished() {
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), eq(KafkaTopics.NOTIFICATION), any())
    }

    private fun cancellationResultConsumer() = OrderCancellationResultConsumer(
        orderRepository, sagaEventLogRepository,
        mock(), StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort), transactionalEventPublisher,
        objectMapper, transactionTemplate, paymentQueryPort, paymentReturnRecorder = mock()
    )

    private fun stubOrder(order: Order) {
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
    }

    private fun orderOf(vararg path: OrderStatus): Order {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        path.forEach { order.updateStatus(it) }
        return order
    }

    private fun payment(status: String) = PaymentInfo(
        id = 1L, orderId = ORDER_ID, amount = BigDecimal("50000"),
        pointAmount = BigDecimal.ZERO, couponId = null, status = status
    )

    private fun message(vararg fields: Pair<String, Any>): String = objectMapper.writeValueAsString(mapOf(*fields))

    companion object {
        private const val ORDER_ID = 1L
        private const val BUYER_ID = 10L
        private const val RESERVATION_ID = "rsv-1"
    }
}
