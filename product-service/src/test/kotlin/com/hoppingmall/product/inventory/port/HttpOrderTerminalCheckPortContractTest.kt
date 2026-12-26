package com.hoppingmall.product.inventory.port

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.config.InternalRestTemplateConfig
import com.hoppingmall.product.inventory.port.OrderTerminalCheckPort.TerminalCheck
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.MDC
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.client.RestTemplateAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientException
import java.time.Duration

@DisplayName("HTTP로 묻는 예약의 주문 끝남 확인이 지키는 약속")
class HttpOrderTerminalCheckPortContractTest : OrderTerminalCheckPortContract() {

    override val port: OrderTerminalCheckPort
        get() = context.getBean(if (callee.reachable) REACHABLE else UNREACHABLE, OrderTerminalCheckPort::class.java)

    override val callee: HttpQueryCallee
        get() = httpCallee

    override val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    private val objectMapper = ObjectMapper()

    override fun calleeAnswers(terminalReservationIds: List<String>, cancelledReservationIds: List<String>) = callee.answers(
        """{"code":"SUCCESS","message":"성공","data":{"terminal_reservation_ids":${json(terminalReservationIds)},""" +
            """"cancelled_reservation_ids":${json(cancelledReservationIds)}}}"""
    )

    override fun reservationIdsAsked(): List<List<String>> = callee.requests.map { request ->
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.uri.path).isEqualTo("/internal/api/v1/orders/terminal-check")
        val body = objectMapper.readTree(request.body)
        assertThat(body.fieldNames().asSequence().toList()).containsExactly("reservation_ids")
        body.path("reservation_ids").map { it.textValue() }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":["r-1"]}}""",
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":["r-1"],"cancelled_reservation_ids":null}}"""
        ]
    )
    fun 취소된_예약_목록이_없거나_null이면_빈_목록이_아니라_null로_돌려준다(body: String) {
        callee.answers(body)

        assertThat(port.check(RESERVATION_IDS)).isEqualTo(TerminalCheck(listOf("r-1"), null))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"code":"FAIL","data":{"terminal_reservation_ids":["r-1"],"cancelled_reservation_ids":[]}}""",
            """{"data":{"terminal_reservation_ids":["r-1"],"cancelled_reservation_ids":[]}}""",
            """{"code":"SUCCESS","data":null}""",
            """{"code":"SUCCESS","data":{"cancelled_reservation_ids":[]}}""",
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":null,"cancelled_reservation_ids":[]}}""",
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":"r-1","cancelled_reservation_ids":[]}}""",
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":["r-1",2],"cancelled_reservation_ids":[]}}""",
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":["r-1"],"cancelled_reservation_ids":"r-1"}}""",
            """{"code":"SUCCESS","data":{"terminal_reservation_ids":["r-1"],"cancelled_reservation_ids":[1]}}""",
            """["r-1"]""",
            ""
        ]
    )
    fun 약속한_모양이_아닌_답은_IllegalStateException이고_다시_묻지_않는다(body: String) {
        callee.answers(body)

        assertThat(assertFailsAskingOnce()).isExactlyInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun 거절_답은_상태별_클라이언트_오류_예외가_그대로_올라온다() {
        callee.answersRequestInvalid()
        assertThat(assertFails()).isInstanceOf(HttpClientErrorException.BadRequest::class.java)
        callee.answersCallerNotTrusted()
        assertThat(assertFails()).isInstanceOf(HttpClientErrorException.Unauthorized::class.java)
        callee.answersAbsent()
        assertThat(assertFails()).isInstanceOf(HttpClientErrorException.NotFound::class.java)
        callee.answersConflict()
        assertThat(assertFails()).isInstanceOf(HttpClientErrorException.Conflict::class.java)
    }

    @Test
    fun 실패_답은_상태별_서버_오류_예외가_그대로_올라온다() {
        callee.answersInternalError()
        assertThat(assertFails()).isInstanceOf(HttpServerErrorException.InternalServerError::class.java)
        callee.answersTemporarilyUnavailable()
        assertThat(assertFails()).isInstanceOf(HttpServerErrorException.ServiceUnavailable::class.java)
    }

    @Test
    fun 연결_실패와_끊김은_ResourceAccessException이_그대로_올라온다() {
        callee.closesConnectionWithoutAnswering()
        assertThat(assertFails()).isInstanceOf(ResourceAccessException::class.java)
        callee.refusesConnection()
        assertThat(assertFails()).isInstanceOf(ResourceAccessException::class.java)
    }

    @Test
    fun 답을_보내다_연결이_끊기면_예외이고_다시_묻지_않는다() {
        callee.breaksOffWhileAnswering()

        assertThat(assertFailsAskingOnce()).isInstanceOf(RestClientException::class.java)
    }

    @Test
    fun 읽을_수_없는_답은_RestClientException이_그대로_올라온다() {
        callee.sendsUndecodableBytes()

        assertThat(assertFails()).isExactlyInstanceOf(RestClientException::class.java)
    }

    @Test
    fun 받는_쪽_상태와_부딪힌다는_답은_예외이고_다시_묻지_않는다() {
        callee.answersConflict()

        assertThat(assertFailsAskingOnce()).isInstanceOf(HttpClientErrorException.Conflict::class.java)
    }

    @Test
    fun 연결을_2초까지만_기다린다() {
        assertThat(connectTimeoutOf(port)).isEqualTo(Duration.ofSeconds(2))
    }

    @Test
    fun 추적_id와_사용자_id를_요청_머리말에_싣는다() {
        calleeAnswers(emptyList(), emptyList())
        MDC.put("traceId", "trace-1")
        MDC.put("globalTraceId", "global-1")
        MDC.put("userId", "10")

        try {
            port.check(RESERVATION_IDS)
        } finally {
            MDC.clear()
        }

        val request = callee.requests.single()
        assertThat(request.header("X-Trace-Id")).isEqualTo("trace-1")
        assertThat(request.header("X-Global-Trace-Id")).isEqualTo("global-1")
        assertThat(request.header("X-User-Id")).isEqualTo("10")
    }

    private fun json(ids: List<String>): String = ids.joinToString(",", "[", "]") { "\"$it\"" }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        RetryAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        RestTemplateAutoConfiguration::class
    )
    @Import(InternalRestTemplateConfig::class, HttpOrderTerminalCheckAdapter::class)
    class TestConfig {
        @Bean(UNREACHABLE)
        fun unreachableOrderTerminalCheckAdapter(restTemplateBuilder: RestTemplateBuilder): HttpOrderTerminalCheckAdapter =
            HttpOrderTerminalCheckAdapter(HttpQueryCallee.UNREACHABLE_URL, restTemplateBuilder)
    }

    companion object {
        private const val UNREACHABLE = "unreachableOrderTerminalCheckAdapter"
        private val REACHABLE: String = HttpOrderTerminalCheckAdapter::class.java.name
        private lateinit var httpCallee: HttpQueryCallee
        private lateinit var context: ConfigurableApplicationContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            httpCallee = HttpQueryCallee()
            context = SpringApplicationBuilder(TestConfig::class.java)
                .web(WebApplicationType.NONE)
                .run("--services.order-service.url=${httpCallee.url}")
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
            httpCallee.close()
        }
    }
}
