package com.hoppingmall.payment.port

import com.hoppingmall.common.grpc.GrpcClientCallConfig
import com.hoppingmall.common.grpc.GrpcClientRequestContextConfig
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.OrderSummaryResponse
import com.hoppingmall.payment.grpc.GrpcOrderSummaryQueryAdapter
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentStatusReader
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.mock
import org.slf4j.MDC
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.type.filter.RegexPatternTypeFilter
import java.math.BigDecimal
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.function.Supplier
import java.util.regex.Pattern

@DisplayName("애플리케이션이 만든 gRPC 채널로 묻는 주문 요약 조회가 지키는 약속")
class GrpcOrderSummaryQueryPortContractTest : OrderSummaryQueryPortContract() {

    override val port: OrderSummaryQueryPort
        get() = adapter(if (callee.reachable) SCANNED else REFUSED)

    override val callee: GrpcQueryCallee
        get() = grpcCallee

    override val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    override fun calleeAnswers(order: OrderSummary) = callee.answers(message(order))

    override fun calleeAnswersWithTotalAmount(totalAmount: String?) = callee.answers(
        OrderSummaryResponse.newBuilder()
            .setOrderId(ORDER_ID)
            .setBuyerId(BUYER_ID)
            .setStatus("PAYING")
            .apply { totalAmount?.let { setTotalAmount(it) } }
            .build()
            .toByteArray()
    )

    override fun orderIdsAsked(): List<Long> = callee.calls.map { OrderIdRequest.parseFrom(it.message).orderId }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["INVALID_ARGUMENT", "ALREADY_EXISTS", "PERMISSION_DENIED", "FAILED_PRECONDITION", "ABORTED", "OUT_OF_RANGE", "UNAUTHENTICATED"]
    )
    fun 요청에_대한_거절은_조회_실패_예외이고_다시_묻지_않으며_서킷은_세지_않는다(code: Status.Code) {
        callee.answersStatus(code.toStatus().withDescription("stub"))

        assertThat(statusCodeOf(assertQueryFails())).isEqualTo(code)

        assertThat(callee.timesAsked()).isEqualTo(1)
        assertThat(circuitBreakerRegistry.allCircuitBreakers).allSatisfy { assertThat(it.metrics.numberOfBufferedCalls).isZero() }
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["CANCELLED", "UNKNOWN", "DEADLINE_EXCEEDED", "RESOURCE_EXHAUSTED", "UNIMPLEMENTED", "INTERNAL", "UNAVAILABLE", "DATA_LOSS"]
    )
    fun 받는_쪽의_고장을_뜻하는_상태는_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다(code: Status.Code) {
        callee.answersStatus(code.toStatus().withDescription("stub"))

        assertThat(statusCodeOf(assertQueryFails())).isEqualTo(code)

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 연결이_거부되면_기한을_기다리지_않고_바로_실패한다() {
        callee.refusesConnection()
        val startedAt = System.nanoTime()

        assertThat(statusCodeOf(assertQueryFails())).isEqualTo(Status.Code.UNAVAILABLE)

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(3))
        assertThat(callee.timesAsked()).isZero()
    }

    @Test
    fun 답을_기다리는_동안_연결이_끊기면_한_번만_묻고_실패하며_다음_조회는_새_연결로_답을_받는다() {
        callee.closesConnectionWithoutAnswering()

        assertThat(statusCodeOf(assertQueryFails())).isEqualTo(Status.Code.UNAVAILABLE)

        assertAskedOnceAndRecordedAsFailure()
        calleeAnswers(ORDER)
        assertThat(port.findOrder(ORDER_ID)).isEqualTo(ORDER)
        assertThat(callee.timesAsked()).isEqualTo(2)
    }

    @Test
    fun 답을_보내다_연결이_끊기면_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.breaksOffWhileAnswering(message(ORDER))

        assertThat(statusCodeOf(assertQueryFails())).isEqualTo(Status.Code.UNAVAILABLE)

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 쉬던_연결이_끊겨_있었으면_다음_조회는_오류_없이_새_연결로_답을_받는다() {
        calleeAnswers(ORDER)
        assertThat(port.findOrder(ORDER_ID)).isEqualTo(ORDER)

        callee.closesIdleConnection()

        assertThat(port.findOrder(ORDER_ID)).isEqualTo(ORDER)
        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsSuccess(2)
    }

    @Test
    fun 받는_쪽이_새_인스턴스로_바뀌어도_다음_조회는_오류_없이_새_연결로_답을_받는다() {
        calleeAnswers(ORDER)
        assertThat(port.findOrder(ORDER_ID)).isEqualTo(ORDER)

        callee.restartsGracefully()

        assertThat(port.findOrder(ORDER_ID)).isEqualTo(ORDER)
        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsSuccess(2)
    }

    @Test
    fun 연결을_기다리는_시간도_5초_안에_들고_지나면_조회_실패_예외이다() {
        val startedAt = System.nanoTime()

        val thrown = catchThrowable { adapter(SILENT).findOrder(ORDER_ID) }

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(7))
        assertThat(statusCodeOf(thrown)).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        assertRecordedAsFailure(1)
    }

    @Test
    fun 사용자_id를_메타데이터에_싣는다() {
        calleeAnswers(ORDER)
        MDC.put("userId", "10")

        try {
            port.findOrder(ORDER_ID)
        } finally {
            MDC.clear()
        }

        assertThat(callee.calls.single().header("x-user-id")).isEqualTo("10")
    }

    @Test
    fun 기한을_직접_걸지_않은_호출에도_기본_기한_5초가_붙는다() {
        calleeAnswers(ORDER)
        val channel = context.getBean(GrpcChannelFactory::class.java).createChannel("order-service")

        OrderQueryServiceGrpc.newBlockingStub(channel)
            .getOrderSummary(OrderIdRequest.newBuilder().setOrderId(ORDER_ID).build())

        assertThat(callee.calls.single().timeLeft).isBetween(Duration.ofMillis(4_001), Duration.ofSeconds(5))
    }

    private fun message(order: OrderSummary): ByteArray =
        OrderSummaryResponse.newBuilder()
            .setOrderId(order.orderId)
            .setBuyerId(order.buyerId)
            .setTotalAmount(order.totalAmount.toPlainString())
            .setStatus(order.status)
            .build()
            .toByteArray()

    private fun statusCodeOf(thrown: Throwable): Status.Code = (thrown.cause as StatusRuntimeException).status.code

    private fun adapter(name: String): OrderSummaryQueryPort = context.getBean(name, OrderSummaryQueryPort::class.java)

    @ImportAutoConfiguration(
        PropertyPlaceholderAutoConfiguration::class,
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        RetryAutoConfiguration::class,
        GrpcClientAutoConfiguration::class
    )
    class TestConfig

    companion object {
        private const val SCANNED = "grpcOrderSummaryQueryAdapter"
        private const val REFUSED = "refusedOrderSummaryQueryAdapter"
        private const val SILENT = "silentOrderSummaryQueryAdapter"
        private val ORDER = OrderSummary(ORDER_ID, BUYER_ID, BigDecimal("30000.00"), "PAYING")
        private lateinit var grpcCallee: GrpcQueryCallee
        private lateinit var silentSocket: ServerSocket
        private lateinit var context: ConfigurableApplicationContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            grpcCallee = GrpcQueryCallee(OrderQueryServiceGrpc.getGetOrderSummaryMethod())
            silentSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            context = SpringApplicationBuilder(TestConfig::class.java)
                .web(WebApplicationType.NONE)
                .initializers(ApplicationContextInitializer<GenericApplicationContext>(::registerGrpcBeans))
                .run(
                    "--grpc.client.order-service.address=${grpcCallee.address}",
                    "--grpc.client.$REFUSED.address=${GrpcQueryCallee.REFUSED_ADDRESS}",
                    "--grpc.client.$REFUSED.negotiation-type=plaintext",
                    "--grpc.client.$SILENT.address=static://127.0.0.1:${silentSocket.localPort}",
                    "--grpc.client.$SILENT.negotiation-type=plaintext"
                )
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
            silentSocket.close()
            grpcCallee.close()
        }

        private fun registerGrpcBeans(context: GenericApplicationContext) {
            context.registerBean(OpenTelemetry::class.java, Supplier { OpenTelemetry.noop() })
            context.registerBean(GrpcClientRequestContextConfig::class.java, Supplier { GrpcClientRequestContextConfig() })
            context.registerBean(GrpcClientCallConfig::class.java, Supplier { GrpcClientCallConfig() })
            context.registerBean(PaymentRepository::class.java, Supplier { mock<PaymentRepository>() })
            context.registerBean(PaymentStatusReader::class.java, Supplier { mock<PaymentStatusReader>() })
            context.registerBean(PaymentCommandService::class.java, Supplier { mock<PaymentCommandService>() })
            context.registerBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
            ClassPathBeanDefinitionScanner(context).apply {
                addExcludeFilter(RegexPatternTypeFilter(Pattern.compile(".*Test\\$.*")))
            }.scan(GrpcOrderSummaryQueryAdapter::class.java.packageName)
            listOf(REFUSED, SILENT).forEach { name ->
                context.registerBean(name, GrpcOrderSummaryQueryAdapter::class.java, Supplier {
                    val channel = context.getBean(GrpcChannelFactory::class.java).createChannel(name)
                    GrpcOrderSummaryQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))
                })
            }
        }
    }
}
