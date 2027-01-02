package com.hoppingmall.payment.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.dlq.reprocess.DLQMessageReprocessor
import com.hoppingmall.dlq.reprocess.DLQReprocessors
import com.hoppingmall.payment.config.PaymentConsumerGroups
import com.hoppingmall.payment.config.PaymentDLQReprocessorConfig
import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.grpc.GrpcInventoryCommandAdapter
import com.hoppingmall.payment.grpc.GrpcProductStatisticsAdapter
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.payment.service.PaymentNotificationService
import com.hoppingmall.payment.payment.service.RefundPointsService
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.refund.service.RefundCompletionConsumer
import com.hoppingmall.payment.refund.service.RefundLocalOperationService
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.grpc.Status
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal
import java.time.LocalDateTime

@Import(
    RefundCompletionConsumer::class,
    RefundLocalOperationService::class,
    GrpcInventoryCommandAdapter::class,
    GrpcProductStatisticsAdapter::class,
    RefundStockRestoreMySqlTestSupport.TestConfig::class
)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, GrpcClientAutoConfiguration::class)
abstract class RefundStockRestoreMySqlTestSupport : MySqlJpaTestSupport() {

    @Autowired
    protected lateinit var consumer: RefundCompletionConsumer

    @Autowired
    private lateinit var dlqReprocessors: DLQReprocessors

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @MockitoBean
    private lateinit var orderCommandPort: OrderCommandPort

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

    @BeforeEach
    fun setUp() {
        listOf("refund_event_log_steps", "refund_event_logs", "payments").forEach { jdbcTemplate.update("DELETE FROM $it") }
        productServer.reset()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @AfterEach
    fun releaseProductServer() {
        productServer.reset()
    }

    protected fun reprocessFromDeadLetter(message: String) =
        dlqReprocessors.reprocess(KafkaTopics.REFUND_COMPLETION, PaymentConsumerGroups.REFUND_COMPLETION, "$ORDER_ID", message)

    protected fun assertFailsWith(code: Status.Code, action: () -> Unit) {
        assertThat(Status.fromThrowable(catchThrowable { action() }).code).isEqualTo(code)
    }

    protected fun assertRefundAppliedOnce(context: String = "") {
        val applied = listOf(PRODUCT_A, PRODUCT_B).flatMap {
            listOf(productServer.increasedStock(it), productServer.refundedStatistics(it))
        }
        assertThat(applied)
            .`as`("상품 A 재고·통계, 상품 B 재고·통계. %s product가 받은 요청 %s", context, productServer.received)
            .containsExactly(3, 3, 2, 2)
    }

    protected fun refundSteps(): List<String> =
        jdbcTemplate.queryForList("SELECT step FROM refund_event_log_steps", String::class.java)

    protected fun refundMessage(withOrderItemId: Boolean): String {
        val payment = Payment.create(
            orderId = ORDER_ID, userId = USER_ID, amount = BigDecimal("50000"), method = PaymentMethod.CREDIT_CARD
        )
        payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-restore", completedAt = LocalDateTime.now())
        val paymentId = paymentRepository.save(payment).id!!
        val items = listOf(Triple(PRODUCT_A, 3, 11L), Triple(PRODUCT_B, 2, 12L)).joinToString(",") { (productId, quantity, itemId) ->
            """{"productId":$productId,"quantity":$quantity,"refundPrice":"10000","orderItemId":${if (withOrderItemId) itemId else null}}"""
        }
        return """
            {"eventType":"RefundCompleted","eventId":"refund-completed-1","refundId":1,"orderId":$ORDER_ID,"paymentId":$paymentId,
             "buyerId":$USER_ID,"refundAmount":"20000","pointRefundAmount":"0","isFullRefund":false,"couponId":null,"items":[$items]}
        """.trimIndent()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun objectMapper(): ObjectMapper = ObjectMapper()

        @Bean
        fun refundCompletionDLQReprocessor(consumer: RefundCompletionConsumer): DLQMessageReprocessor =
            PaymentDLQReprocessorConfig().refundCompletionDLQReprocessor(consumer)

        @Bean
        fun dlqReprocessors(reprocessors: List<DLQMessageReprocessor>): DLQReprocessors = DLQReprocessors(reprocessors)
    }

    companion object {
        private const val USER_ID = 300L
        private const val ORDER_ID = 100L
        private const val PRODUCT_A = 101L
        private const val PRODUCT_B = 102L

        @JvmStatic
        protected val productServer = ProductRefundServer()

        @JvmStatic
        @DynamicPropertySource
        fun productServiceAddress(registry: DynamicPropertyRegistry) {
            registry.add("grpc.client.product-service.address") { productServer.address }
        }
    }
}
