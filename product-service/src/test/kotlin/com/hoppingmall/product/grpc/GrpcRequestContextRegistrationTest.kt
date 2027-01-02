package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPools
import com.hoppingmall.common.grpc.InternalTokenServerInterceptor
import com.hoppingmall.product.ProductServiceApplication
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.service.HeldStockReader
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.InventoryReservationQueue
import com.hoppingmall.product.inventory.service.ReserveDeadline
import com.hoppingmall.product.product.domain.repository.ProductImageRepository
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import com.hoppingmall.product.product.service.ProductStockReader
import io.grpc.CallOptions
import io.grpc.Channel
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

@DisplayName("product-service에 등록된 gRPC 요청 문맥 인터셉터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcRequestContextRegistrationTest {

    private val seenInRepository = ConcurrentLinkedQueue<Map<String, String>>()
    private val traceIdsInDriverScope = ConcurrentLinkedQueue<String>()
    private val sampledInRepository = ConcurrentLinkedQueue<Boolean>()
    private val threadsInRepository = ConcurrentLinkedQueue<String>()
    private val reserves = ConcurrentLinkedQueue<Pair<String, Long?>>()
    private val stockCommandThreads = ConcurrentLinkedQueue<Pair<String, String>>()
    private val inventoryCommandService = mock<InventoryCommandService> {
        on { batchReserveStock(any(), any()) } doAnswer {
            reserves.add(Thread.currentThread().name to ReserveDeadline.current())
            mapOf(7L to "rsv-1")
        }
        on { confirmReservations(any()) } doAnswer {
            record("confirm")
            true
        }
        on { cancelReservations(any()) } doAnswer { record("cancel") }
        on { cancelConfirmedReservations(any()) } doAnswer { record("cancelConfirmed") }
        on { increaseStock(any(), any()) } doAnswer { record("increase") }
    }
    private val productStatisticsCommandService = mock<ProductStatisticsCommandService> {
        on { incrementRefundStats(any(), any(), any()) } doAnswer { record("refundStatistics") }
    }
    private val appliedRequestKeyGuard = mock<AppliedRequestKeyGuard> {
        on { applyOnce(any(), any(), any()) } doAnswer { it.getArgument<() -> Unit>(2).invoke() }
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
                assertThat(it - "spanId").isEqualTo(SENT + ("service" to "product-service"))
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
                assertThat(it).containsAllEntriesOf(SENT + mapOf("service" to "product-service", "traceId" to CALLER_TRACE_ID))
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
    fun 예약은_크기가_48인_예약_풀에서_돌고_기한이_없는_호출은_인터셉터를_모두_거쳐도_기한이_없다(profile: String) {
        startedWith(profile).use { context ->
            assertThat(reservedOver(context, CallOptions.DEFAULT)).isEqualTo("rsv-1")
            assertThat(reservedOver(context, CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS))).isEqualTo("rsv-1")

            assertThat(reserves.map { it.first }).hasSize(2).allSatisfy { assertThat(it).startsWith("grpc-handler-inventory-reserve-") }
            assertThat(reserves.map { it.second == null }).containsExactly(true, false)
            assertThat(context.getBean(GrpcHandlerPools::class.java).executors.getValue("inventory-reserve").maximumPoolSize).isEqualTo(48)
            assertThat(
                context.getBean(MeterRegistry::class.java).find("inventory.command.rejected").tag("command", "reserve").counters()
                    .associate { it.id.getTag("reason") to it.count() }
            ).isEqualTo(mapOf("sold_out" to 0.0, "busy" to 0.0, "budget_exceeded" to 0.0, "key_conflict" to 0.0))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 두_취소는_크기가_112인_취소_풀에서_확정과_증가는_24인_명령_풀에서_일하고_거절_지표가_0으로_있다(profile: String) {
        startedWith(profile).use { context ->
            over(context) { it.batchCancelReservations(InventoryCommandTestServer.cancelRequest("rsv-1")) }
            over(context) { it.batchCancelConfirmedReservations(InventoryCommandTestServer.cancelConfirmedRequest("rsv-1")) }
            over(context) { it.batchConfirmReservations(InventoryCommandTestServer.confirmRequest("rsv-1")) }
            over(context) { it.increaseStock(InventoryCommandTestServer.increaseRequest(7L, 1, "key-1")) }

            assertThat(stockCommandThreads.map { it.first to it.second.substringBeforeLast("-") }).containsExactly(
                "cancel" to "grpc-handler-inventory-cancel",
                "cancelConfirmed" to "grpc-handler-inventory-cancel",
                "confirm" to "grpc-handler-product-command",
                "increase" to "grpc-handler-product-command"
            )
            val pools = context.getBean(GrpcHandlerPools::class.java).executors
            assertThat(pools.getValue("inventory-cancel").maximumPoolSize).isEqualTo(112)
            assertThat(pools.getValue("product-command").maximumPoolSize).isEqualTo(24)
            assertThat(
                context.getBean(MeterRegistry::class.java).find("inventory.command.rejected").counters()
                    .filter { it.id.getTag("command") != "reserve" }
                    .associate { it.id.getTag("command") to it.id.getTag("reason") to it.count() }
            ).isEqualTo(
                mapOf(
                    ("confirm" to "not_confirmable") to 0.0,
                    ("cancel" to "busy") to 0.0,
                    ("cancel_confirmed" to "busy") to 0.0
                )
            )
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 환불_통계는_확정과_증가가_쓰는_크기가_24인_명령_풀에서_더한다(profile: String) {
        startedWith(profile).use { context ->
            overChannel(context) { channel ->
                ProductStatisticsCommandServiceGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .applyRefund(
                        applyRefundRequest {
                            productId = 7L
                            quantity = 1L
                            amount = "1000"
                            requestKey = "key-1-stat"
                        }
                    )
            }

            assertThat(stockCommandThreads.map { it.first to it.second.substringBeforeLast("-") })
                .containsExactly("refundStatistics" to "grpc-handler-product-command")
            assertThat(context.getBean(GrpcHandlerPools::class.java).executors.getValue("product-command").maximumPoolSize).isEqualTo(24)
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
        val repository = mock<ProductRepository> {
            on { findNullableById(any()) } doAnswer {
                Span.getInvalid().makeCurrent().use { traceIdsInDriverScope.add(MDC.get("traceId")) }
                threadsInRepository.add(Thread.currentThread().name)
                sampledInRepository.add(Span.current().spanContext.isSampled)
                seenInRepository.add(MDC.getCopyOfContextMap().orEmpty())
                null
            }
        }
        context.registerBean(ProductRepository::class.java, Supplier { repository })
        context.registerBean(ProductImageRepository::class.java, Supplier { mock<ProductImageRepository>() })
        context.registerBean(ProductStockReader::class.java, Supplier { mock<ProductStockReader>() })
        context.registerBean(InventoryCommandService::class.java, Supplier { inventoryCommandService })
        context.registerBean(InventoryReservationQueue::class.java, Supplier { reservationQueue() })
        context.registerBean(HeldStockReader::class.java, Supplier { mock<HeldStockReader>() })
        context.registerBean(AppliedRequestKeyGuard::class.java, Supplier { appliedRequestKeyGuard })
        context.registerBean(ProductStatisticsCommandService::class.java, Supplier { productStatisticsCommandService })
        context.registerBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
        val scanned = ProductServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(context).apply {
            addExcludeFilter { reader, _ -> !GRPC_SERVER_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private fun serverInterceptors(context: ConfigurableApplicationContext): List<String> =
        context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.map { it.javaClass.simpleName }

    private fun clientInterceptors(context: ConfigurableApplicationContext): List<String> =
        context.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors.map { it.javaClass.simpleName }

    private fun record(command: String) {
        stockCommandThreads.add(command to Thread.currentThread().name)
    }

    private fun over(
        context: ConfigurableApplicationContext,
        call: (InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub) -> Any
    ) = overChannel(context) { channel ->
        call(InventoryCommandServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS))
    }

    private fun overChannel(context: ConfigurableApplicationContext, call: (Channel) -> Any) {
        val channel = NettyChannelBuilder
            .forAddress("127.0.0.1", context.getBean(GrpcServerProperties::class.java).port)
            .usePlaintext()
            .build()
        val headers = Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, TOKEN) }
        try {
            call(ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers)))
        } finally {
            channel.shutdownNow()
        }
    }

    private fun reservedOver(context: ConfigurableApplicationContext, options: CallOptions): String {
        val channel = NettyChannelBuilder
            .forAddress("127.0.0.1", context.getBean(GrpcServerProperties::class.java).port)
            .usePlaintext()
            .build()
        val headers = Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, TOKEN) }
        try {
            return ClientCalls.blockingUnaryCall(
                ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
                InventoryCommandServiceGrpc.getBatchReserveStockMethod(),
                options,
                InventoryCommandTestServer.reserveRequest("key-1", 7L to 1)
            ).reserved.reservationsList.single().reservationId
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
                ProductQueryServiceGrpc.getFindProductByIdMethod(),
                CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
                ProductIdRequest.newBuilder().setProductId(7L).build()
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
