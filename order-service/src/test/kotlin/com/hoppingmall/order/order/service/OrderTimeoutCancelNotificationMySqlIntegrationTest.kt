package com.hoppingmall.order.order.service

import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.idempotency.IdempotencyTxRecorder
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.order.grpc.GrpcPaymentQueryAdapter
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.HttpPaymentCommandAdapter
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.OrderStockReservation
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.order.support.pendingStockRestorations
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.grpc.PaymentOrderIdRequest
import com.hoppingmall.payment.grpc.PaymentQueryServiceGrpc
import com.hoppingmall.payment.grpc.PaymentResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("취소 요청 시간 초과로 취소된 주문은 order가 알림을 따로 보내지 않음")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderTimeoutCancelNotificationMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val restTemplate: RestTemplate = mock()

    private val paymentQueryStub: PaymentQueryServiceGrpc.PaymentQueryServiceBlockingStub = mock()

    private val inventoryCommandPort: InventoryCommandPort = mock()

    private val transactionalEventPublisher: TransactionalEventPublisher = mock()

    private lateinit var scheduler: OrderTimeoutScheduler

    @BeforeEach
    fun setUp() {
        scheduler = newScheduler()
    }

    @Test
    fun 취소_실패를_거쳐_다시_요청한_취소가_시간_초과에서_결제_취소로_확인되면_주문을_취소하고_알림은_결제_쪽에_맡긴다() {
        val orderId = saveOrder(
            listOf(
                OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED,
                OrderStatus.CANCEL_FAILED, OrderStatus.CANCEL_REQUESTED
            )
        )
        givenPayment(orderId, "CANCELLED")

        scheduler.checkTimedOutOrders()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(notifications(orderId)).isEmpty()
    }

    @Test
    fun 취소_실패를_거치지_않은_취소_요청도_시간_초과에서_취소되면_order는_알림을_보내지_않는다() {
        val orderId = saveOrder(listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED))
        givenPayment(orderId, "CANCELLED")

        scheduler.checkTimedOutOrders()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(notifications(orderId)).isEmpty()
    }

    @Test
    fun 취소된_뒤_다시_돌아도_주문은_CANCELLED로_남고_알림을_보내지_않는다() {
        val orderId = saveOrder(listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED))
        givenPayment(orderId, "CANCELLED")

        scheduler.checkTimedOutOrders()
        ageOrder(orderId)
        scheduler.checkTimedOutOrders()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(notifications(orderId)).isEmpty()
    }

    @Test
    fun 결제가_아직_취소되지_않았으면_주문을_취소하지_않는다() {
        val orderId = saveOrder(listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED))
        givenPayment(orderId, "SUCCESS")

        scheduler.checkTimedOutOrders()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_REQUESTED.name)
        assertThat(notifications(orderId)).isEmpty()
    }

    private fun newScheduler(): OrderTimeoutScheduler {
        val restTemplateBuilder: RestTemplateBuilder = mock()
        whenever(restTemplateBuilder.connectTimeout(any())).thenReturn(restTemplateBuilder)
        whenever(restTemplateBuilder.readTimeout(any())).thenReturn(restTemplateBuilder)
        whenever(restTemplateBuilder.build()).thenReturn(restTemplate)
        val transactionTemplate = TransactionTemplate(transactionManager)
        val orderCommandService = OrderCommandServiceImpl(
            orderRepository, orderItemRepository, mock<CartItemRepository>(),
            inventoryCommandPort,
            mock<OrderMetrics>(), transactionTemplate,
            mock<ReservationFence>(), mock<IdempotencyTxRecorder>(),
            OrderStockReservation(inventoryCommandPort),
            OrderCancellation(
                orderRepository, orderItemRepository, mock(), StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort),
                HttpPaymentCommandAdapter(PAYMENT_URL, restTemplateBuilder),
                transactionalEventPublisher, mock<OrderMetrics>(), transactionTemplate, mock<RefundRepository>()
            ),
            OrderCreationCheck(mock<CartItemRepository>(), mock<ProductQueryPort>())
        )
        return OrderTimeoutScheduler(
            orderRepository,
            orderCommandService,
            GrpcPaymentQueryAdapter(paymentQueryStub),
            mock(), StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort),
            transactionalEventPublisher,
            transactionTemplate
        )
    }

    private fun saveOrder(path: List<OrderStatus>): Long {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        path.forEach { order.updateStatus(it) }
        val orderId = orderRepository.save(order).id!!
        orderItemRepository.save(
            OrderItem.create(
                orderId = orderId, sellerId = 5L, productId = 100L,
                productName = "상품", productPrice = BigDecimal("50000"),
                quantity = 1, reservationId = "rsv-$orderId"
            )
        )
        ageOrder(orderId)
        return orderId
    }

    private fun ageOrder(orderId: Long) {
        jdbcTemplate.update(
            "UPDATE orders SET updated_at = ? WHERE id = ?",
            LocalDateTime.now().minusMinutes(6),
            orderId
        )
    }

    private fun givenPayment(orderId: Long, status: String) {
        whenever(paymentQueryStub.findPaymentByOrderId(PaymentOrderIdRequest.newBuilder().setOrderId(orderId).build()))
            .thenReturn(
                PaymentResponse.newBuilder()
                    .setId(900L).setOrderId(orderId).setAmount("50000")
                    .setPointAmount("0").setStatus(status)
                    .build()
            )
    }

    private fun notifications(orderId: Long): List<Map<*, *>> {
        val captor = argumentCaptor<Any>()
        verify(transactionalEventPublisher, atLeast(0)).publishEvent(
            any(), eq(orderId.toString()), any(), captor.capture(),
            eq(KafkaTopics.NOTIFICATION), any()
        )
        return captor.allValues.map { it as Map<*, *> }
    }

    private fun orderStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    companion object {
        private const val BUYER_ID = 10L
        private const val PAYMENT_URL = "http://localhost:8085"
    }
}
