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
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.MetadataUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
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
        stub("default-dispatcher-1", "42").findOrderItemsByOrderId(REQUEST)

        assertThat(executedSql("default-dispatcher-1"))
            .isNotEmpty()
            .allSatisfy { assertThat(it).startsWith("/* traceId=default-dispatcher-1 userId=42 */ ") }
    }

    @Test
    fun IO_디스패처로_옮겨_도는_조회의_SQL에_traceId와_userId가_있다() {
        assertThrows<StatusRuntimeException> { stub("io-dispatcher-1", "43").getOrderSummary(REQUEST) }

        assertThat(executedSql("io-dispatcher-1"))
            .isNotEmpty()
            .allSatisfy { assertThat(it).startsWith("/* traceId=io-dispatcher-1 userId=43 */ ") }
    }

    @Test
    fun 숫자가_아닌_userId는_SQL에_닿지_않는다() {
        stub("bad-user-1", "7 */ DROP TABLE orders /*").findOrderItemsByOrderId(REQUEST)

        assertThat(executedSql("bad-user-1"))
            .isNotEmpty()
            .allSatisfy { assertThat(it).startsWith("/* traceId=bad-user-1 */ ").doesNotContain("DROP") }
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

    private companion object {
        val REQUEST: OrderIdRequest = OrderIdRequest.newBuilder().setOrderId(7L).build()
    }
}
