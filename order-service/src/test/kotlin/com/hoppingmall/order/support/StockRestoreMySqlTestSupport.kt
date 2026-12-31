package com.hoppingmall.order.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.config.HttpReadTimeoutConfig
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.idempotency.IdempotencyTxRecorder
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.order.internal.InternalOrderController
import com.hoppingmall.order.internal.InternalOrderQueryService
import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.metrics.StockRestorationMetrics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.service.OrderCancellation
import com.hoppingmall.order.order.service.OrderCancellationResultConsumer
import com.hoppingmall.order.order.service.OrderCommandServiceImpl
import com.hoppingmall.order.order.service.OrderCreationCheck
import com.hoppingmall.order.order.service.OrderSagaConsumer
import com.hoppingmall.order.order.service.OrderTimeoutScheduler
import com.hoppingmall.order.order.service.StockRestorationDelivery
import com.hoppingmall.order.order.service.StockRestorationRecorder
import com.hoppingmall.order.order.service.StockRestorationScheduler
import com.hoppingmall.order.order.service.ReservationFence
import com.hoppingmall.order.grpc.GrpcInventoryCommandAdapter
import com.hoppingmall.order.port.HttpInventoryCommandAdapter
import com.hoppingmall.order.port.HttpPaymentCommandAdapter
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.OrderStockReservation
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.shipping.service.ShippingCommandServiceImpl
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import com.sun.net.httpserver.HttpServer
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.LocalDateTime

@Import(
    OrderCommandServiceImpl::class,
    OrderStockReservation::class,
    OrderCancellation::class,
    OrderCreationCheck::class,
    ReservationFence::class,
    OrderSagaConsumer::class,
    OrderCancellationResultConsumer::class,
    StockRestorationRecorder::class,
    StockRestorationDelivery::class,
    HttpInventoryCommandAdapter::class,
    GrpcInventoryCommandAdapter::class,
    HttpPaymentCommandAdapter::class,
    ShippingCommandServiceImpl::class,
    InternalOrderController::class,
    InternalOrderQueryService::class,
    StockRestoreMySqlTestSupport.TestConfig::class
)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
abstract class StockRestoreMySqlTestSupport : MySqlJpaTestSupport() {

    @Autowired
    protected lateinit var orderCommandService: OrderCommandServiceImpl

    @Autowired
    protected lateinit var orderSagaConsumer: OrderSagaConsumer

    @Autowired
    protected lateinit var cancellationResultConsumer: OrderCancellationResultConsumer

    @Autowired
    protected lateinit var orderRepository: OrderRepository

    @Autowired
    protected lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    protected lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Autowired
    protected lateinit var inventoryCommandPort: InventoryCommandPort

    @Autowired
    protected lateinit var stockRestorationRepository: StockRestorationRepository

    @Autowired
    protected lateinit var stockRestorationRecorder: StockRestorationRecorder

    @Autowired
    protected lateinit var stockRestorationDelivery: StockRestorationDelivery

    @Autowired
    protected lateinit var shippingCommandService: ShippingCommandServiceImpl

    @Autowired
    protected lateinit var internalOrderController: InternalOrderController

    @Autowired
    protected lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    protected lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @MockitoBean
    protected lateinit var productQueryPort: ProductQueryPort

    @MockitoBean
    protected lateinit var paymentQueryPort: PaymentQueryPort

    @MockitoBean
    protected lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @MockitoBean
    protected lateinit var orderMetrics: OrderMetrics

    @MockitoBean
    protected lateinit var sagaCompensationMetrics: SagaCompensationMetrics

    @MockitoBean
    protected lateinit var idempotencyTxRecorder: IdempotencyTxRecorder

    protected val productServer: ProductStockServer get() = PRODUCT_SERVER

    protected val orderTimeoutScheduler: OrderTimeoutScheduler by lazy {
        OrderTimeoutScheduler(
            orderRepository, orderCommandService, paymentQueryPort, stockRestorationRecorder,
            stockRestorationDelivery, transactionalEventPublisher, TransactionTemplate(transactionManager)
        )
    }

    protected val meterRegistry = SimpleMeterRegistry()

    protected val stockRestorationScheduler: StockRestorationScheduler by lazy { newStockRestorationScheduler() }

    @BeforeEach
    fun setUpStockRestore() {
        STOCK_RESTORE_TABLES.forEach { jdbcTemplate.update("DELETE FROM $it") }
        productServer.start()
        productServer.reset()
        resetCircuitBreakers()
    }

    @AfterEach
    fun releaseProductServer() {
        productServer.reset()
    }

    protected fun resetCircuitBreakers() {
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    protected fun newStockRestorationScheduler() = StockRestorationScheduler(
        stockRestorationRepository, stockRestorationDelivery, StockRestorationMetrics(meterRegistry),
        batchSize = 100, retryBaseMs = 10_000, retryMaxMs = 60_000, warnAfterAttempts = 5,
        retentionDays = 30, cleanupBatchSize = 2
    )

    protected fun runStockRestorationWhenDue() {
        resetCircuitBreakers()
        makeRestorationsDue()
        stockRestorationScheduler.run()
    }

    protected fun makeRestorationsDue() {
        jdbcTemplate.update("UPDATE stock_restorations SET next_attempt_at = created_at WHERE completed_at IS NULL")
    }

    protected fun paymentCompletedMessage(orderId: Long, transactionId: String): String =
        """{"paymentId":$PAYMENT_ID,"orderId":$orderId,"userId":$BUYER_ID,"amount":50000,"pointAmount":0,"transactionId":"$transactionId"}"""

    protected fun restoration(orderId: Long): Map<String, Any?>? =
        jdbcTemplate.queryForList("SELECT * FROM stock_restorations WHERE order_id = ?", orderId).singleOrNull()

    protected fun saveOrder(status: OrderStatus, vararg items: OrderedItem): Long {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        STATUS_PATHS.getValue(status).forEach { order.updateStatus(it) }
        val orderId = orderRepository.save(order).id!!
        items.forEach { item ->
            orderItemRepository.save(
                OrderItem.create(
                    orderId = orderId, sellerId = 5L, productId = item.productId,
                    productName = "상품-${item.productId}", productPrice = BigDecimal("10000"),
                    quantity = item.quantity, reservationId = item.reservationId
                )
            )
            productServer.putStock(item.productId, STOCK_BEFORE_ORDER - item.quantity)
            item.reservationId?.let { productServer.putReservation(it, item.productId, item.quantity, item.reservationStatus) }
        }
        return orderId
    }

    protected fun ageOrder(orderId: Long, minutesAgo: Long = 20) {
        jdbcTemplate.update(
            "UPDATE orders SET updated_at = ? WHERE id = ?", LocalDateTime.now().minusMinutes(minutesAgo), orderId
        )
    }

    protected fun givenPayment(orderId: Long, status: String) {
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(orderId)).thenReturn(
            PaymentInfo(
                id = PAYMENT_ID, orderId = orderId, amount = BigDecimal("50000"),
                pointAmount = BigDecimal.ZERO, couponId = null, status = status
            )
        )
    }

    protected fun orderStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    protected fun sagaSteps(eventId: String): List<String> = jdbcTemplate.queryForList(
        "SELECT s.step FROM saga_event_log_steps s JOIN saga_event_logs l ON l.id = s.saga_event_log_id WHERE l.event_id = ?",
        String::class.java, eventId
    )

    protected fun cancellationCompletedMessage(orderId: Long, eventId: String): String =
        """{"eventType":"PaymentCancellationCompleted","eventId":"$eventId","orderId":$orderId,"paymentId":$PAYMENT_ID}"""

    protected fun cancellationFailedMessage(orderId: Long, eventId: String): String =
        """{"eventType":"PaymentCancellationFailed","eventId":"$eventId","orderId":$orderId,"reason":"결제 취소 처리 중 오류"}"""

    protected fun paymentCancelledMessage(orderId: Long, eventId: String): String =
        """{"eventType":"PaymentCancelled","eventId":"$eventId","orderId":$orderId,"paymentId":$PAYMENT_ID}"""

    protected fun assertStockRestoredOnce(vararg productIds: Long) {
        productIds.forEach { productId ->
            assertThat(productServer.stock(productId))
                .`as`("상품 %d의 재고 (주문 전 %d), product가 받은 요청 %s", productId, STOCK_BEFORE_ORDER, productServer.received)
                .isEqualTo(STOCK_BEFORE_ORDER)
        }
    }

    data class OrderedItem(
        val productId: Long,
        val quantity: Int,
        val reservationId: String? = null,
        val reservationStatus: String = "CONFIRMED"
    )

    @TestConfiguration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun inventoryCommandStub(): InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub = mock()

        @Bean
        fun transactionTemplate(transactionManager: PlatformTransactionManager): TransactionTemplate =
            TransactionTemplate(transactionManager)

        @Bean
        fun restTemplateBuilder(): RestTemplateBuilder =
            RestTemplateBuilder(HttpReadTimeoutConfig().readTimeoutRestTemplateCustomizer())

        @Bean
        fun objectMapper(): ObjectMapper = jacksonObjectMapper()

        @Bean
        fun kafkaEventMapper(objectMapper: ObjectMapper): KafkaEventMapper = KafkaEventMapper(objectMapper)
    }

    companion object {
        const val BUYER_ID = 10L
        const val PAYMENT_ID = 900L
        const val PRODUCT_A = 100L
        const val PRODUCT_B = 200L
        const val STOCK_BEFORE_ORDER = 10

        private val PRODUCT_SERVER = ProductStockServer()

        private val PAYMENT_SERVER: HttpServer by lazy {
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
                it.createContext("/") { exchange ->
                    exchange.requestBody.readAllBytes()
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
                it.start()
            }
        }

        private val STOCK_RESTORE_TABLES =
            listOf("stock_restorations", "saga_event_log_steps", "saga_event_logs", "refund_items", "refunds", "shippings")

        private val STATUS_PATHS = mapOf(
            OrderStatus.CREATED to emptyList(),
            OrderStatus.PAYING to listOf(OrderStatus.PAYING),
            OrderStatus.PAID to listOf(OrderStatus.PAYING, OrderStatus.PAID),
            OrderStatus.SHIPPED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED),
            OrderStatus.CANCEL_REQUESTED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED),
            OrderStatus.CANCEL_FAILED to listOf(
                OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED
            )
        )

        @JvmStatic
        @DynamicPropertySource
        fun serviceUrls(registry: DynamicPropertyRegistry) {
            registry.add("services.product-service.url") { PRODUCT_SERVER.url }
            registry.add("services.payment-service.url") { "http://127.0.0.1:${PAYMENT_SERVER.address.port}" }
        }
    }
}
