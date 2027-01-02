package com.hoppingmall.settlement.port

import com.google.protobuf.ByteString
import com.hoppingmall.common.grpc.GrpcServerErrorLogConfig
import com.hoppingmall.common.grpc.GrpcServerHealthConfig
import com.hoppingmall.common.grpc.GrpcServerInternalTokenConfig
import com.hoppingmall.common.grpc.GrpcServerTelemetryConfig
import com.hoppingmall.order.grpc.CompletedRefundListResponse
import com.hoppingmall.order.grpc.CompletedRefundResponse
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.settlement.grpc.GrpcOrderItemQueryAdapter
import com.hoppingmall.settlement.grpc.GrpcRefundQueryAdapter
import com.hoppingmall.settlement.grpc.GrpcSellerQueryAdapter
import com.hoppingmall.user.grpc.SellerByUserIdRequest
import com.hoppingmall.user.grpc.SellerQueryServiceGrpc
import net.devh.boot.grpc.client.config.GrpcChannelsProperties
import io.opentelemetry.api.OpenTelemetry
import net.devh.boot.grpc.client.inject.GrpcClient
import net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.MDC
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.boot.actuate.health.HealthIndicator
import org.springframework.core.io.ClassPathResource
import org.springframework.util.ClassUtils
import org.springframework.util.unit.DataSize
import java.util.Properties

@DisplayName("운영 프로필로 띄운 정산의 gRPC 클라이언트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcClientProfileTest {

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 세_조회_모두_내부_토큰과_사용자_id와_추적_정보를_싣고_10초_기한으로_묻는다(profile: String) {
        val context = startedWith(profile)
        MDC.put("userId", "10")

        try {
            SettlementQuery.entries.forEach {
                context.callee.answers(it.bytes)
                assertThat(it.ask(context)).isEqualTo(it.answer)
            }
        } finally {
            MDC.clear()
        }

        assertThat(context.callee.calls.map { ByteString.copyFrom(it.message) })
            .isEqualTo(SettlementQuery.entries.map { it.question.toByteString() })
        assertThat(context.callee.calls).allSatisfy {
            assertThat(it.header("x-internal-token")).isEqualTo("test-internal-token")
            assertThat(it.header("x-user-id")).isEqualTo("10")
            assertThat(it.header("traceparent")).isNotBlank()
            assertThat(it.millisLeft).isBetween(9_000L, 10_000L)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 요청의_traceId와_globalTraceId를_싣고_추적_안쪽에서_한_번만_싣는다(profile: String) {
        val context = startedWith(profile)
        context.callee.answers(SettlementQuery.SELLER.bytes)
        val span = context.beans.getBean(OpenTelemetry::class.java).getTracer("test").spanBuilder("request").startSpan()
        val traceId = span.spanContext.traceId

        try {
            span.makeCurrent().use {
                MDC.put("traceId", traceId)
                MDC.put("globalTraceId", "global-trace-1")
                SettlementQuery.SELLER.ask(context)
            }
        } finally {
            span.end()
            MDC.clear()
        }

        val call = context.callee.calls.single()
        assertThat(call.header("x-trace-id")).isEqualTo(traceId)
        assertThat(call.header("x-global-trace-id")).isEqualTo("global-trace-1")
        assertThat(
            context.beans.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors.map { it.javaClass.simpleName }
        )
            .filteredOn { it in setOf("TracingClientInterceptor", "GrpcRequestContextClientInterceptor") }
            .containsExactly("TracingClientInterceptor", "GrpcRequestContextClientInterceptor")
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 추적을_꺼_둔_운영_설정에서도_보내는_쪽은_추적까지_이_순서로_한_번씩_거친다(profile: String) {
        val beans = startedWith(profile).beans

        assertThat(beans.environment.getProperty("management.tracing.enabled")).isEqualTo("false")
        assertThat(beans.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors.map { it.javaClass.simpleName })
            .containsExactly(
                "TracingClientInterceptor",
                "GrpcRequestContextClientInterceptor",
                "DeadlineClientInterceptor",
                "InternalTokenClientInterceptor"
            )
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 사용자_id가_없으면_머리말을_비워_둔다(profile: String) {
        val context = startedWith(profile)
        context.callee.answers(SettlementQuery.SELLER.bytes)

        SettlementQuery.SELLER.ask(context)

        assertThat(context.callee.calls.single().header("x-user-id")).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 기한을_정하지_않은_호출에는_5초_기한이_붙는다(profile: String) {
        val context = startedWith(profile)
        context.callee.answers(SettlementQuery.SELLER.bytes)

        SellerQueryServiceGrpc.newBlockingStub(context.channel("user-service"))
            .findSellerByUserId(SellerByUserIdRequest.newBuilder().setUserId(10).build())

        assertThat(context.callee.calls.single().millisLeft).isBetween(4_000L, 5_000L)
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 기본_크기_제한_4MiB를_넘는_목록도_받는다(profile: String) {
        val context = startedWith(profile)
        val longName = "가".repeat(LONGER_THAN_DEFAULT_LIMIT / 3)
        val items = OrderItemListResponse.newBuilder().addItems(
            OrderItemResponse.newBuilder().setId(11).setProductName(longName).setProductPrice("1.00").setTotalPrice("1.00")
        ).build().toByteArray()
        val refunds = CompletedRefundListResponse.newBuilder().addAllRefunds(
            List(REFUNDS_LARGER_THAN_DEFAULT_LIMIT) { REFUND }
        ).build().toByteArray()
        assertThat(listOf(items.size, refunds.size)).allSatisfy { assertThat(it).isGreaterThan(DEFAULT_LIMIT) }

        context.callee.answers(items)
        assertThat((SettlementQuery.ORDER_ITEMS.ask(context) as List<*>)).hasSize(1)

        context.callee.answers(refunds)
        assertThat((SettlementQuery.REFUNDS.ask(context) as List<*>)).hasSize(REFUNDS_LARGER_THAN_DEFAULT_LIMIT)
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 주문_서비스의_답은_64MB까지_받는다(profile: String) {
        val channels = startedWith(profile).beans.getBean(GrpcChannelsProperties::class.java)

        assertThat(channels.getChannel("order-service").maxInboundMessageSize).isEqualTo(DataSize.ofMegabytes(64))
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 다른_서비스와의_연결_상태를_정산의_헬스에_넣지_않는다(profile: String) {
        assertThat(startedWith(profile).beans.getBeansOfType(HealthIndicator::class.java)).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = [DOCKER, K8S])
    fun 공용_모듈의_gRPC_서버_설정은_켜지지_않는다(profile: String) {
        val beans = startedWith(profile).beans

        assertThat(beans.getBeansOfType(GrpcServerErrorLogConfig::class.java)).isEmpty()
        assertThat(beans.getBeansOfType(GrpcServerHealthConfig::class.java)).isEmpty()
        assertThat(beans.getBeansOfType(GrpcServerInternalTokenConfig::class.java)).isEmpty()
        assertThat(beans.getBeansOfType(GrpcServerTelemetryConfig::class.java)).isEmpty()
    }

    @Test
    fun gRPC_서버를_띄우는_라이브러리가_없다() {
        assertThat(ClassUtils.isPresent("net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration", javaClass.classLoader)).isFalse()
    }

    @ParameterizedTest
    @CsvSource(
        "application.yml, localhost, localhost",
        "application-docker.yml, order-service, user-service",
        "application-k8s.yml, order-service.hoppingmall.svc.cluster.local, user-service.hoppingmall.svc.cluster.local"
    )
    fun 주문_서비스와_사용자_서비스의_gRPC_포트를_평문으로_부른다(file: String, orderHost: String, userHost: String) {
        val properties = propertiesOf(file)

        assertThat(properties.getProperty("grpc.client.order-service.address")).isEqualTo("dns:///$orderHost:9094")
        assertThat(properties.getProperty("grpc.client.order-service.negotiation-type")).isEqualTo("plaintext")
        assertThat(properties.getProperty("grpc.client.user-service.address")).isEqualTo("dns:///$userHost:9082")
        assertThat(properties.getProperty("grpc.client.user-service.negotiation-type")).isEqualTo("plaintext")
    }

    @Test
    fun 주문_항목과_환불은_주문_서비스에_판매자는_사용자_서비스에_묻는다() {
        assertThat(channelOf(GrpcOrderItemQueryAdapter::class.java)).isEqualTo("order-service")
        assertThat(channelOf(GrpcRefundQueryAdapter::class.java)).isEqualTo("order-service")
        assertThat(channelOf(GrpcSellerQueryAdapter::class.java)).isEqualTo("user-service")
    }

    private fun channelOf(adapter: Class<*>): String =
        adapter.declaredConstructors.single().parameters.single().getAnnotation(GrpcClient::class.java).value

    private fun startedWith(profile: String): GrpcSettlementQueryContext =
        contexts.getValue(profile).also { it.callee.forgetEverything() }

    private fun propertiesOf(file: String): Properties = YamlPropertiesFactoryBean()
        .apply { setResources(ClassPathResource(file)) }
        .getObject()!!

    companion object {
        private const val DOCKER = "docker"
        private const val K8S = "k8s"
        private const val DEFAULT_LIMIT = 4 * 1024 * 1024
        private const val LONGER_THAN_DEFAULT_LIMIT = 5 * 1024 * 1024
        private const val REFUNDS_LARGER_THAN_DEFAULT_LIMIT = 240_000
        private val REFUND = CompletedRefundResponse.newBuilder().setRefundId(1_000_000_000_000L).setRefundAmount("1234567890.12").setReturnShippingFee("0").build()
        private lateinit var contexts: Map<String, GrpcSettlementQueryContext>

        @JvmStatic
        @BeforeAll
        fun startContexts() {
            contexts = listOf(DOCKER, K8S).associateWith { GrpcSettlementQueryContext(it) }
        }

        @JvmStatic
        @AfterAll
        fun stopContexts() {
            contexts.values.forEach { it.close() }
        }
    }
}
