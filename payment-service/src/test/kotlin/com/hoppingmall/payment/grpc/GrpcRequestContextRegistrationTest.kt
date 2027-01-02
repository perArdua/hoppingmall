package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPools
import com.hoppingmall.common.grpc.InternalTokenServerInterceptor
import com.hoppingmall.payment.PaymentServiceApplication
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.exception.PaymentNotFoundException
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentStatusReader
import io.grpc.CallOptions
import io.grpc.ClientInterceptors
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.MetadataUtils
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.trace.Span
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorRegistry
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.config.GrpcServerProperties
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.slf4j.MDC
import org.springframework.boot.WebApplicationType
import org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.context.support.GenericApplicationContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

@DisplayName("payment-service에 등록된 gRPC 요청 문맥 인터셉터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcRequestContextRegistrationTest {

    private val seenInRepository = ConcurrentLinkedQueue<Map<String, String>>()
    private val traceIdsInDriverScope = ConcurrentLinkedQueue<String>()
    private val sampledInRepository = ConcurrentLinkedQueue<Boolean>()
    private val threadsInRepository = ConcurrentLinkedQueue<String>()
    private val cancelThreads = ConcurrentLinkedQueue<String>()
    private val paymentCommandService = mock<PaymentCommandService> {
        on { findPaymentIdByOrderId(any()) } doAnswer {
            cancelThreads.add("조회 " + Thread.currentThread().name)
            1L
        }
        on { cancelOrConfirmCancelled(any()) } doAnswer {
            cancelThreads.add("취소 " + Thread.currentThread().name)
            throw PaymentNotFoundException()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 받는_쪽은_예외_로그와_내부_토큰과_추적과_요청_문맥과_예외_대응과_처리_풀을_이_순서로_한_번씩_거친다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(serverInterceptors(context)).containsExactly(
                "GrpcServerErrorLogInterceptor",
                "GrpcRequestScope",
                "InternalTokenServerInterceptor",
                "TracingServerInterceptor",
                "GrpcRequestContextServerInterceptor",
                "GrpcServerExceptionMappingInterceptor",
                "GrpcHandlerPoolServerInterceptor"
            )
            assertThat(context.containsBean("grpcHandlerPoolMetricsInitializer")).isTrue()
            assertThat(context.containsBean("grpcHandlerDrain")).isTrue()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 보내는_쪽이_거치는_인터셉터는_이_순서로_한_번씩이다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(clientInterceptors(context)).containsExactly(
                "TracingClientInterceptor",
                "GrpcRequestContextClientInterceptor",
                "DeadlineClientInterceptor",
                "InternalTokenClientInterceptor"
            )
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 보내는_쪽은_추적_안쪽에서_요청_문맥을_한_번_싣는다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(clientInterceptors(context))
                .filteredOn { it in setOf("TracingClientInterceptor", "GrpcRequestContextClientInterceptor") }
                .containsExactly("TracingClientInterceptor", "GrpcRequestContextClientInterceptor")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 추적을_끄면_추적_인터셉터만_빠지고_저장소가_DB_드라이버의_추적이_닫힌_뒤에도_머리말의_값을_본다(profile: String) {
        startedWith(profile, tracing = false).use { context ->
            assertThat(serverInterceptors(context)).containsExactly(
                "GrpcServerErrorLogInterceptor",
                "GrpcRequestScope",
                "InternalTokenServerInterceptor",
                "GrpcRequestContextServerInterceptor",
                "GrpcServerExceptionMappingInterceptor",
                "GrpcHandlerPoolServerInterceptor"
            )
            assertThat(clientInterceptors(context))
                .contains("GrpcRequestContextClientInterceptor")
                .doesNotContain("TracingClientInterceptor")

            assertThat(statusOf(context)).isEqualTo(Status.Code.NOT_FOUND)

            assertThat(seenInRepository.toList()).isNotEmpty().allSatisfy {
                assertThat(it - "spanId").isEqualTo(SENT + ("service" to "payment-service"))
            }
            assertThat(traceIdsInDriverScope.toSet()).isEqualTo(setOf("0".repeat(32)))
            assertThat(sampledInRepository.toSet()).isEqualTo(setOf(false))
            assertThat(threadsInRepository.toList()).isNotEmpty().allSatisfy { assertThat(it).startsWith("grpc-handler-default-") }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 설정_파일대로_추적을_켜면_저장소가_부른_쪽에서_이어진_추적의_값을_본다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(statusOf(context)).isEqualTo(Status.Code.NOT_FOUND)

            assertThat(seenInRepository.toList()).isNotEmpty().allSatisfy {
                assertThat(it).containsAllEntriesOf(SENT + mapOf("service" to "payment-service", "traceId" to CALLER_TRACE_ID))
                assertThat(it["spanId"]).matches("[0-9a-f]{16}").isNotEqualTo(CALLER_SPAN_ID)
            }
            assertThat(sampledInRepository.toSet()).isEqualTo(setOf(true))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 내부_토큰이_다르면_저장소에_닿지_않는다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(statusOf(context, token = "wrong-token")).isEqualTo(Status.Code.UNAUTHENTICATED)

            assertThat(seenInRepository).isEmpty()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 결제_취소는_크기가_24인_취소_풀에서_돌고_거절_지표가_등록된다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(cancelledOver(context).hasNoPayment()).isTrue()

            assertThat(cancelThreads.toList()).satisfiesExactly(
                { assertThat(it).startsWith("조회 grpc-handler-payment-cancel-") },
                { assertThat(it).startsWith("취소 grpc-handler-payment-cancel-") }
            )
            assertThat(context.getBean(GrpcHandlerPools::class.java).executors.getValue("payment-cancel").maximumPoolSize).isEqualTo(24)
            assertThat(
                context.getBean(MeterRegistry::class.java).find("payment.command.rejected").counters()
                    .associate { it.id.getTag("reason") to it.count() }
            ).isEqualTo(mapOf("no_payment" to 1.0, "pending" to 0.0, "not_cancellable" to 0.0))
        }
    }

    private fun startedWith(profile: String, tracing: Boolean? = null): ConfigurableApplicationContext =
        SpringApplicationBuilder(TestConfig::class.java)
            .web(WebApplicationType.NONE)
            .profiles(profile)
            .initializers(ApplicationContextInitializer<GenericApplicationContext>(::registerGrpcBeans))
            .run(
                *listOfNotNull(
                    "--internal.service.token=$TOKEN",
                    "--grpc.server.address=127.0.0.1",
                    "--grpc.server.port=0",
                    tracing?.let { "--management.tracing.enabled=$it" }
                ).toTypedArray()
            )

    private fun registerGrpcBeans(context: GenericApplicationContext) {
        val repository = mock<PaymentRepository> {
            on { findByActiveOrderId(any()) } doAnswer {
                Span.getInvalid().makeCurrent().use { traceIdsInDriverScope.add(MDC.get("traceId")) }
                threadsInRepository.add(Thread.currentThread().name)
                sampledInRepository.add(Span.current().spanContext.isSampled)
                seenInRepository.add(MDC.getCopyOfContextMap().orEmpty())
                null
            }
        }
        context.registerBean(PaymentRepository::class.java, Supplier { repository })
        context.registerBean(PaymentStatusReader::class.java, Supplier { mock<PaymentStatusReader>() })
        context.registerBean(PaymentCommandService::class.java, Supplier { paymentCommandService })
        context.registerBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
        val scanned = PaymentServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(context).apply {
            addExcludeFilter { reader, _ -> !GRPC_SERVER_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private fun serverInterceptors(context: ConfigurableApplicationContext): List<String> =
        context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.map { it.javaClass.simpleName }

    private fun clientInterceptors(context: ConfigurableApplicationContext): List<String> =
        context.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors.map { it.javaClass.simpleName }

    private fun cancelledOver(context: ConfigurableApplicationContext): CancelPaymentByOrderResponse {
        val channel = NettyChannelBuilder
            .forAddress("127.0.0.1", context.getBean(GrpcServerProperties::class.java).port)
            .usePlaintext()
            .build()
        val headers = Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, TOKEN) }
        try {
            return PaymentCommandServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .cancelPaymentByOrder(cancelPaymentByOrderRequest { orderId = 7L })
        } finally {
            channel.shutdownNow()
        }
    }

    private fun statusOf(context: ConfigurableApplicationContext, token: String = TOKEN): Status.Code {
        val headers = Metadata()
        val sent = mapOf(
            "x-internal-token" to token,
            "x-trace-id" to SENT["traceId"],
            "x-global-trace-id" to SENT["globalTraceId"],
            "x-user-id" to SENT["userId"],
            "traceparent" to "00-$CALLER_TRACE_ID-$CALLER_SPAN_ID-01"
        )
        sent.forEach { (name, value) -> headers.put(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER), value) }
        val channel: ManagedChannel = NettyChannelBuilder
            .forAddress("127.0.0.1", context.getBean(GrpcServerProperties::class.java).port)
            .usePlaintext()
            .build()
        try {
            ClientCalls.blockingUnaryCall(
                ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
                PaymentQueryServiceGrpc.getFindPaymentByOrderIdMethod(),
                CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
                PaymentOrderIdRequest.newBuilder().setOrderId(7L).build()
            )
            return Status.Code.OK
        } catch (e: StatusRuntimeException) {
            return e.status.code
        } finally {
            channel.shutdownNow()
        }
    }

    @ImportAutoConfiguration(
        PropertyPlaceholderAutoConfiguration::class,
        OpenTelemetryAutoConfiguration::class,
        OpenTelemetryTracingAutoConfiguration::class,
        MicrometerTracingAutoConfiguration::class,
        GrpcServerAutoConfiguration::class,
        GrpcServerFactoryAutoConfiguration::class,
        GrpcClientAutoConfiguration::class
    )
    class TestConfig

    private companion object {
        const val TOKEN = "test-internal-token"
        const val CALLER_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        const val CALLER_SPAN_ID = "b7ad6b7169203331"
        val SENT = mapOf("traceId" to "4bf92f3577b34da6a3ce929d0e0e4736", "globalTraceId" to "global-trace-1", "userId" to "42")
        val GRPC_SERVER_CLASS = Regex(""".+\.grpc\.(?!\w*(Adapter|RetryConfig)$)\w+""")
    }
}
