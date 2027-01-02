package com.hoppingmall.order.internal

import com.hoppingmall.common.config.TraceCommentHibernateCustomizer
import com.hoppingmall.common.grpc.GrpcRequestContextKeys
import com.hoppingmall.common.grpc.GrpcRequestContextServerInterceptor
import com.hoppingmall.order.grpc.GrpcOrderQueryService
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc.OrderQueryServiceBlockingStub
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.MetadataUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.WebApplicationType
import org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import java.net.InetSocketAddress

@Import(TraceCommentHibernateCustomizer::class)
@DisplayName("gRPC로 받은 조회가 MySQL에서 실행한 SQL의 주석")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcRequestSqlCommentMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var service: GrpcOrderQueryService

    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun startServer() {
        server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
            .addService(service)
            .intercept(GrpcRequestContextServerInterceptor("order-service"))
            .build()
            .start()
        channel = NettyChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()
    }

    @AfterEach
    fun stopServer() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    @Test
    fun 기본_디스패처에서_도는_조회의_SQL에_traceId와_userId가_있다() {
        stub(DEFAULT_DISPATCHER, "42").findOrderItemsByOrderId(REQUEST)

        assertThat(executedSql(DEFAULT_DISPATCHER))
            .isNotEmpty()
            .allSatisfy { assertThat(it).startsWith("/* traceId=$DEFAULT_DISPATCHER userId=42 */ ") }
    }

    @Test
    fun IO_디스패처로_옮겨_도는_조회의_SQL에_traceId와_userId가_있다() {
        val answer = assertThrows<StatusRuntimeException> { stub(IO_DISPATCHER, "43").getOrderSummary(REQUEST) }

        assertThat(answer.status.code).isEqualTo(Status.Code.NOT_FOUND)

        assertThat(executedSql(IO_DISPATCHER))
            .isNotEmpty()
            .allSatisfy { assertThat(it).startsWith("/* traceId=$IO_DISPATCHER userId=43 */ ") }
    }

    @Test
    fun 숫자가_아닌_userId는_SQL에_닿지_않는다() {
        stub(BAD_USER, "7 */ DROP TABLE orders /*").findOrderItemsByOrderId(REQUEST)

        assertThat(executedSql(BAD_USER))
            .isNotEmpty()
            .allSatisfy { assertThat(it).startsWith("/* traceId=$BAD_USER */ ").doesNotContain("DROP") }
    }

    private fun stub(traceId: String, userId: String): OrderQueryServiceBlockingStub {
        val headers = Metadata().apply {
            put(GrpcRequestContextKeys.TRACE_ID, traceId)
            put(GrpcRequestContextKeys.USER_ID, userId)
        }
        return OrderQueryServiceGrpc.newBlockingStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
    }

    private fun executedSql(traceId: String): List<String> = jdbcTemplate.queryForList(
        "SELECT SQL_TEXT FROM performance_schema.events_statements_history WHERE SQL_TEXT LIKE ?",
        String::class.java,
        "/* traceId=$traceId %"
    )

    @ImportAutoConfiguration(
        OpenTelemetryAutoConfiguration::class,
        OpenTelemetryTracingAutoConfiguration::class,
        MicrometerTracingAutoConfiguration::class
    )
    class TracingConfig

    companion object {
        private const val DEFAULT_DISPATCHER = "4bf92f3577b34da6a3ce929d0e0e4736"
        private const val IO_DISPATCHER = "0af7651916cd43dd8448eb211c80319c"
        private const val BAD_USER = "463ac35c9f6413ad48485a3953bb6124"
        private val REQUEST: OrderIdRequest = OrderIdRequest.newBuilder().setOrderId(7L).build()
        private lateinit var tracing: ConfigurableApplicationContext

        @JvmStatic
        @BeforeAll
        fun startTracing() {
            tracing = SpringApplicationBuilder(TracingConfig::class.java)
                .web(WebApplicationType.NONE)
                .run("--management.tracing.enabled=false")
        }

        @JvmStatic
        @AfterAll
        fun stopTracing() = tracing.close()
    }
}
