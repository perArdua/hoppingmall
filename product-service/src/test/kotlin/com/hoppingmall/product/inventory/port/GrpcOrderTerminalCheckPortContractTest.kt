package com.hoppingmall.product.inventory.port

import com.hoppingmall.common.grpc.GrpcClientCallConfig
import com.hoppingmall.common.grpc.GrpcClientRequestContextConfig
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.TerminalCheckRequest
import com.hoppingmall.order.grpc.TerminalCheckResponse
import com.hoppingmall.product.grpc.GrpcOrderTerminalCheckAdapter
import com.hoppingmall.product.grpc.reservationQueue
import com.hoppingmall.product.inventory.port.OrderTerminalCheckPort.TerminalCheck
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.service.HeldStockReader
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.InventoryReservationQueue
import com.hoppingmall.product.product.domain.repository.ProductImageRepository
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import com.hoppingmall.product.product.service.ProductStockReader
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
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.function.Supplier
import java.util.regex.Pattern

@DisplayName("애플리케이션이 만든 gRPC 채널로 묻는 예약의 주문 끝남 확인이 지키는 약속")
class GrpcOrderTerminalCheckPortContractTest : OrderTerminalCheckPortContract() {

    override val port: OrderTerminalCheckPort
        get() = adapter(if (callee.reachable) SCANNED else REFUSED)

    override val callee: GrpcQueryCallee
        get() = grpcCallee

    override val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    override fun calleeAnswers(terminalReservationIds: List<String>, cancelledReservationIds: List<String>) =
        callee.answers(message(terminalReservationIds, cancelledReservationIds))

    override fun reservationIdsAsked(): List<List<String>> =
        callee.calls.map { TerminalCheckRequest.parseFrom(it.message).reservationIdsList.toList() }

    @Test
    fun 예약_id를_다듬거나_합치거나_걸러_내거나_다시_줄_세우지_않는다() {
        calleeAnswers(CONFUSABLE_IDS.reversed(), CONFUSABLE_IDS.drop(1) + "r-not-terminal")

        assertThat(port.check(CONFUSABLE_IDS))
            .isEqualTo(TerminalCheck(CONFUSABLE_IDS.reversed(), CONFUSABLE_IDS.drop(1) + "r-not-terminal"))

        assertThat(reservationIdsAsked()).containsExactly(CONFUSABLE_IDS)
    }

    @Test
    fun 받는_쪽의_한도를_넘게_물어도_자르거나_나누지_않고_거절을_예외로_올린다() {
        val reservationIds = (1..501).map { "reservation-%04d".format(it) }
        callee.answersRequestInvalid()

        val thrown = catchThrowable { port.check(reservationIds) }

        assertThat(statusCodeOf(thrown)).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(reservationIdsAsked()).containsExactly(reservationIds)
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code::class, names = ["OK"], mode = EnumSource.Mode.EXCLUDE)
    fun 실패_상태는_StatusRuntimeException이_그대로_올라오고_다시_묻지_않는다(code: Status.Code) {
        callee.answersStatus(code.toStatus().withDescription("stub"))

        assertThat(statusCodeOf(assertFailsAskingOnce())).isEqualTo(code)
    }

    @Test
    fun 연결이_거부되면_기한을_기다리지_않고_바로_실패한다() {
        callee.refusesConnection()
        val startedAt = System.nanoTime()

        assertThat(statusCodeOf(assertFails())).isEqualTo(Status.Code.UNAVAILABLE)

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(3))
        assertThat(callee.timesAsked()).isZero()
    }

    @Test
    fun 답을_기다리는_동안_연결이_끊기면_한_번만_묻고_실패하며_다음_확인은_새_연결로_답을_받는다() {
        callee.closesConnectionWithoutAnswering()

        assertThat(statusCodeOf(assertFailsAskingOnce())).isEqualTo(Status.Code.UNAVAILABLE)

        calleeAnswers(ANSWER.terminalReservationIds, CANCELLED)
        assertThat(port.check(RESERVATION_IDS)).isEqualTo(ANSWER)
        assertThat(callee.timesAsked()).isEqualTo(2)
    }

    @Test
    fun 답을_보내다_연결이_끊기면_받은_만큼을_답으로_쓰지_않고_예외이다() {
        callee.breaksOffWhileAnswering(message(ANSWER.terminalReservationIds, CANCELLED))

        assertThat(statusCodeOf(assertFailsAskingOnce())).isEqualTo(Status.Code.UNAVAILABLE)
    }

    @Test
    fun 쉬던_연결이_끊겨_있었으면_다음_확인은_오류_없이_새_연결로_답을_받는다() {
        calleeAnswers(ANSWER.terminalReservationIds, CANCELLED)
        assertThat(port.check(RESERVATION_IDS)).isEqualTo(ANSWER)

        callee.closesIdleConnection()

        assertThat(port.check(RESERVATION_IDS)).isEqualTo(ANSWER)
        assertThat(callee.timesAsked()).isEqualTo(2)
    }

    @Test
    fun 받는_쪽이_새_인스턴스로_바뀌어도_다음_확인은_오류_없이_새_연결로_답을_받는다() {
        calleeAnswers(ANSWER.terminalReservationIds, CANCELLED)
        assertThat(port.check(RESERVATION_IDS)).isEqualTo(ANSWER)

        callee.restartsGracefully()

        assertThat(port.check(RESERVATION_IDS)).isEqualTo(ANSWER)
        assertThat(callee.timesAsked()).isEqualTo(2)
    }

    @Test
    fun 연결을_기다리는_시간도_5초_안에_들고_지나면_예외이다() {
        val startedAt = System.nanoTime()

        val thrown = catchThrowable { adapter(SILENT).check(RESERVATION_IDS) }

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(7))
        assertThat(statusCodeOf(thrown)).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
    }

    @Test
    fun 사용자_id를_메타데이터에_싣는다() {
        calleeAnswers(emptyList(), emptyList())
        MDC.put("userId", "10")

        try {
            port.check(RESERVATION_IDS)
        } finally {
            MDC.clear()
        }

        assertThat(callee.calls.single().header("x-user-id")).isEqualTo("10")
    }

    @Test
    fun 기한을_직접_걸지_않은_호출에도_기본_기한_5초가_붙는다() {
        calleeAnswers(emptyList(), emptyList())
        val channel = context.getBean(GrpcChannelFactory::class.java).createChannel("order-service")

        OrderQueryServiceGrpc.newBlockingStub(channel).checkOrdersTerminal(TerminalCheckRequest.getDefaultInstance())

        assertThat(callee.calls.single().timeLeft).isBetween(Duration.ofMillis(4_001), Duration.ofSeconds(5))
    }

    private fun message(terminalReservationIds: List<String>, cancelledReservationIds: List<String>): ByteArray =
        TerminalCheckResponse.newBuilder()
            .addAllTerminalReservationIds(terminalReservationIds)
            .addAllCancelledReservationIds(cancelledReservationIds)
            .build()
            .toByteArray()

    private fun statusCodeOf(thrown: Throwable): Status.Code = (thrown as StatusRuntimeException).status.code

    private fun adapter(name: String): OrderTerminalCheckPort = context.getBean(name, OrderTerminalCheckPort::class.java)

    @ImportAutoConfiguration(
        PropertyPlaceholderAutoConfiguration::class,
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        RetryAutoConfiguration::class,
        GrpcClientAutoConfiguration::class
    )
    class TestConfig

    companion object {
        private const val SCANNED = "grpcOrderTerminalCheckAdapter"
        private const val REFUSED = "refusedOrderTerminalCheckAdapter"
        private const val SILENT = "silentOrderTerminalCheckAdapter"
        private val CANCELLED = listOf("r-1")
        private val ANSWER = TerminalCheck(listOf("r-3", "r-1"), CANCELLED)
        private val CONFUSABLE_IDS = listOf(
            "f47ac10b-58cc-4372-a567-0e02b2c3d479",
            "F47AC10B-58CC-4372-A567-0E02B2C3D479",
            "f47ac10b-58cc-4372-a567-0e02b2c3d470",
            " f47ac10b-58cc-4372-a567-0e02b2c3d479 ",
            "f47ac10b-58cc-4372-a567-0e02b2c3d479",
            "예약-1"
        )
        private lateinit var grpcCallee: GrpcQueryCallee
        private lateinit var silentSocket: ServerSocket
        private lateinit var context: ConfigurableApplicationContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            grpcCallee = GrpcQueryCallee(OrderQueryServiceGrpc.getCheckOrdersTerminalMethod())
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
            context.registerBean(ProductRepository::class.java, Supplier { mock<ProductRepository>() })
            context.registerBean(ProductImageRepository::class.java, Supplier { mock<ProductImageRepository>() })
            context.registerBean(ProductStockReader::class.java, Supplier { mock<ProductStockReader>() })
            context.registerBean(InventoryCommandService::class.java, Supplier { mock<InventoryCommandService>() })
            context.registerBean(InventoryReservationQueue::class.java, Supplier { reservationQueue() })
            context.registerBean(HeldStockReader::class.java, Supplier { mock<HeldStockReader>() })
            context.registerBean(AppliedRequestKeyGuard::class.java, Supplier { mock<AppliedRequestKeyGuard>() })
            context.registerBean(ProductStatisticsCommandService::class.java, Supplier { mock<ProductStatisticsCommandService>() })
            context.registerBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
            ClassPathBeanDefinitionScanner(context).apply {
                addExcludeFilter(RegexPatternTypeFilter(Pattern.compile(".*Test\\$.*")))
            }.scan(GrpcOrderTerminalCheckAdapter::class.java.packageName)
            listOf(REFUSED, SILENT).forEach { name ->
                context.registerBean(name, GrpcOrderTerminalCheckAdapter::class.java, Supplier {
                    val channel = context.getBean(GrpcChannelFactory::class.java).createChannel(name)
                    GrpcOrderTerminalCheckAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))
                })
            }
        }
    }
}
