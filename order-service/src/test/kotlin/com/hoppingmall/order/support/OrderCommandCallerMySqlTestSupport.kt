package com.hoppingmall.order.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.idempotency.IdempotencyAspect
import com.hoppingmall.idempotency.IdempotencyService
import com.hoppingmall.idempotency.IdempotencyTxRecorder
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.metrics.StockRestorationMetrics
import com.hoppingmall.order.order.controller.OrderController
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import com.hoppingmall.order.order.exception.OrderBusyExceptionHandler
import com.hoppingmall.order.order.service.OrderCancellation
import com.hoppingmall.order.order.service.OrderCommandServiceImpl
import com.hoppingmall.order.order.service.OrderCreationCheck
import com.hoppingmall.order.order.service.OrderQueryService
import com.hoppingmall.order.order.service.OrderSagaConsumer
import com.hoppingmall.order.order.service.OrderTimeoutScheduler
import com.hoppingmall.order.order.service.ReservationFence
import com.hoppingmall.order.order.service.StockRestorationDelivery
import com.hoppingmall.order.order.service.StockRestorationRecorder
import com.hoppingmall.order.order.service.StockRestorationScheduler
import com.hoppingmall.order.port.CommandCallee
import com.hoppingmall.order.port.CommandKind
import com.hoppingmall.order.port.GrpcPaymentCommandTransport
import com.hoppingmall.order.port.OrderStockReservation
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.shipping.service.ShippingCommandService
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.redisson.api.RLock
import org.redisson.api.RedissonClient
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.domain.EntityScan
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.support.TransactionTemplate
import java.nio.charset.StandardCharsets

@Import(
    OrderController::class,
    IdempotencyAspect::class,
    IdempotencyService::class,
    IdempotencyTxRecorder::class,
    OrderCommandServiceImpl::class,
    OrderStockReservation::class,
    OrderCancellation::class,
    OrderCreationCheck::class,
    ReservationFence::class,
    OrderBusyExceptionHandler::class,
    OrderSagaConsumer::class,
    StockRestorationRecorder::class,
    StockRestorationDelivery::class,
    GrpcPaymentCommandTransport::class,
    OrderCommandCallerMySqlTestSupport.TestConfig::class
)
@DirtiesContext
abstract class OrderCommandCallerMySqlTestSupport : MySqlJpaTestSupport() {

    @Autowired
    @Qualifier("inventoryCallee")
    protected lateinit var inventoryCallee: CommandCallee

    @Autowired
    @Qualifier("paymentCallee")
    protected lateinit var paymentCallee: CommandCallee

    @Autowired
    protected lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @Autowired
    protected lateinit var orderController: OrderController

    @Autowired
    private lateinit var orderBusyExceptionHandler: OrderBusyExceptionHandler

    @Autowired
    protected lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderCommandService: OrderCommandServiceImpl

    @Autowired
    private lateinit var stockRestorationRepository: StockRestorationRepository

    @Autowired
    private lateinit var stockRestorationRecorder: StockRestorationRecorder

    @Autowired
    private lateinit var stockRestorationDelivery: StockRestorationDelivery

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @MockitoBean
    protected lateinit var productQueryPort: ProductQueryPort

    @MockitoBean
    protected lateinit var paymentQueryPort: PaymentQueryPort

    @MockitoBean
    protected lateinit var orderQueryService: OrderQueryService

    @MockitoBean
    protected lateinit var shippingCommandService: ShippingCommandService

    @MockitoBean
    protected lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @MockitoBean
    protected lateinit var orderMetrics: OrderMetrics

    @MockitoBean
    protected lateinit var sagaCompensationMetrics: SagaCompensationMetrics

    @MockitoBean
    protected lateinit var redissonClient: RedissonClient

    protected lateinit var mockMvc: MockMvc

    protected val orderTimeoutScheduler: OrderTimeoutScheduler by lazy {
        OrderTimeoutScheduler(
            orderRepository, orderCommandService, paymentQueryPort, stockRestorationRecorder,
            stockRestorationDelivery, transactionalEventPublisher, transactionTemplate
        )
    }

    protected val stockRestorationScheduler: StockRestorationScheduler by lazy {
        StockRestorationScheduler(
            stockRestorationRepository, stockRestorationDelivery, StockRestorationMetrics(SimpleMeterRegistry()),
            batchSize = 100, retryBaseMs = 10_000, retryMaxMs = 60_000, warnAfterAttempts = 5,
            retentionDays = 30, cleanupBatchSize = 1000
        )
    }

    protected val inventoryBreaker: CircuitBreaker get() = circuitBreakerRegistry.circuitBreaker("inventory-command")

    protected val commandsReceived: List<CommandKind> get() = inventoryCallee.received.map { it.kind }

    @BeforeEach
    fun setUpCaller() {
        CALLER_TABLES.forEach { jdbcTemplate.update("DELETE FROM $it") }
        forgetEarlierCalls()
        val lock = mock<RLock>()
        whenever(lock.tryLock(any(), any(), any())).thenReturn(true)
        whenever(redissonClient.getLock(any<String>())).thenReturn(lock)
        mockMvc = MockMvcBuilders.standaloneSetup(orderController)
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setMessageConverters(MappingJackson2HttpMessageConverter(objectMapper))
            .setControllerAdvice(GlobalExceptionHandler(objectMapper), orderBusyExceptionHandler)
            .build()
        val principal = UserPrincipal.of(BUYER_ID, "BUYER")
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun releaseCaller() {
        SecurityContextHolder.clearContext()
        inventoryCallee.forgetEverything()
        paymentCallee.forgetEverything()
    }

    protected fun forgetEarlierCalls() {
        inventoryCallee.forgetEverything()
        paymentCallee.forgetEverything()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    protected fun orderStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    protected fun answerOf(result: MvcResult): BuyerAnswer {
        val body = objectMapper.readTree(result.response.getContentAsString(StandardCharsets.UTF_8))
        return BuyerAnswer(
            result.response.status,
            body.path("code").textValue(),
            body.path("message").textValue(),
            result.response.getHeader("Retry-After")
        )
    }

    data class BuyerAnswer(val status: Int, val code: String, val message: String, val retryAfter: String? = null)

    @TestConfiguration(proxyBeanMethods = false)
    @EntityScan(basePackages = ["com.hoppingmall.order", "com.hoppingmall.idempotency"])
    @EnableJpaRepositories(basePackages = ["com.hoppingmall.order", "com.hoppingmall.idempotency"])
    class TestConfig {
        @Bean
        fun kafkaEventMapper(objectMapper: ObjectMapper): KafkaEventMapper = KafkaEventMapper(objectMapper)
    }

    companion object {
        const val BUYER_ID = 10L
        const val SELLER_ID = 5L
        const val PRODUCT_A = 100L
        const val PRODUCT_B = 200L
        private val CALLER_TABLES =
            listOf("cart_items", "idempotency_records", "stock_restorations", "saga_event_log_steps", "saga_event_logs")
    }
}
