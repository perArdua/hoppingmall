package com.hoppingmall.gateway.filter

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.NettyRoutingFilter
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import java.net.ConnectException

@DisplayName("뒷단 호출 실패를 응답으로 바꾸는 필터와 오류 처리기")
@DisplayNameGeneration(ReplaceUnderscores::class)
class BackendFailureGlobalFilterTest {

    private val filter = BackendFailureGlobalFilter()
    private val handler = BackendFailureExceptionHandler()
    private val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/orders").build())

    private fun errorAfterHandling(result: Mono<Void>): Throwable? =
        result.then(Mono.empty<Throwable>()).onErrorResume { Mono.just(it) }.block()

    private fun errorAfterRoutingFailure(e: Throwable): Throwable? =
        errorAfterHandling(
            filter.filter(exchange, GatewayFilterChain { Mono.error(e) }).onErrorResume { handler.handle(exchange, it) }
        )

    @Test
    fun 이미_응답이_나갔으면_오류를_그대로_넘기고_다시_쓰지_않는다() {
        val failure = ConnectException("Connection refused")
        exchange.response.statusCode = HttpStatus.OK
        exchange.response.writeWith(Mono.just(exchange.response.bufferFactory().wrap("data:first".toByteArray()))).block()

        assertThat(errorAfterRoutingFailure(failure)).isSameAs(failure)
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(exchange.response.bodyAsString.block()).isEqualTo("data:first")
    }

    @Test
    fun 연결_실패를_원인으로만_가진_오류는_그대로_넘긴다() {
        val failure = RedisConnectionFailureException("Unable to connect to Redis", ConnectException("Connection refused"))

        assertThat(errorAfterRoutingFailure(failure)).isSameAs(failure)
        assertThat(exchange.response.isCommitted).isFalse()
    }

    @Test
    fun 라우팅에서_나지_않은_연결_실패는_그대로_넘긴다() {
        val failure = ConnectException("Connection refused")

        assertThat(errorAfterHandling(handler.handle(exchange, failure))).isSameAs(failure)
        assertThat(exchange.response.isCommitted).isFalse()
    }

    @Test
    fun 레이트리밋과_응답_쓰기와_신원_증명_필터보다_안쪽에서_라우팅만_감싼다() {
        assertThat(filter.order)
            .isGreaterThan(NettyWriteResponseFilter.WRITE_RESPONSE_FILTER_ORDER)
            .isGreaterThan(RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER)
            .isGreaterThan(IdentityProofGlobalFilter.ORDER)
            .isLessThan(NettyRoutingFilter.ORDER)
    }
}
