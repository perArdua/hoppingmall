package com.hoppingmall.payment.port

import com.hoppingmall.common.config.InternalRestTemplateConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.retry.RetryRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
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
import org.springframework.web.client.ResourceAccessException
import java.math.BigDecimal
import java.time.Duration

@DisplayName("HTTP로 묻는 주문 요약 조회가 지키는 약속")
class HttpOrderSummaryQueryPortContractTest : OrderSummaryQueryPortContract() {

    override val port: OrderSummaryQueryPort
        get() = context.getBean(if (callee.reachable) REACHABLE else UNREACHABLE, OrderSummaryQueryPort::class.java)

    override val callee: HttpQueryCallee
        get() = httpCallee

    override val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    private val retryRegistry: RetryRegistry = context.getBean(RetryRegistry::class.java)

    override fun calleeAnswers(order: OrderSummary) = callee.answers(json(order))

    override fun calleeAnswersWithTotalAmount(totalAmount: String?) = callee.answers(
        """{"code":"SUCCESS","message":"성공","data":{"orderId":7,"buyerId":10,""" +
            totalAmount?.let { """"totalAmount":"$it",""" }.orEmpty() + """"status":"PAYING"}}"""
    )

    override fun orderIdsAsked(): List<Long> = callee.requests.map {
        assertThat(it.method).isEqualTo("GET")
        assertThat(it.uri.path).startsWith(ORDER_PATH)
        it.uri.path.removePrefix(ORDER_PATH).toLong()
    }

    @Test
    fun 답에_주문이_비어_있으면_null이고_서킷은_성공으로_센다() {
        callee.answers("""{"code":"SUCCESS","message":"성공","data":null}""")

        assertThat(port.findOrder(ORDER_ID)).isNull()

        assertRecordedAsSuccess(1)
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_서킷이_실패로_센다() {
        callee.answersCallerNotTrusted()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽_상태와_부딪힌다는_답은_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.answersConflict()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 재시도는_세_번으로_설정돼_있지만_서킷의_대체_메서드가_예외를_먼저_바꿔_한_번도_다시_부르지_않는다() {
        val retry = retryRegistry.retry("order-query")
        val failedWithoutRetry = retry.metrics.numberOfFailedCallsWithoutRetryAttempt
        callee.refusesConnection()

        val thrown = assertQueryFails()

        assertThat(retry.retryConfig.maxAttempts).isEqualTo(3)
        assertThat(thrown.cause).isInstanceOf(ResourceAccessException::class.java)
        assertThat(retry.retryConfig.exceptionPredicate.test(thrown.cause)).isTrue()
        assertThat(retry.retryConfig.exceptionPredicate.test(thrown)).isFalse()
        assertThat(retry.metrics.numberOfFailedCallsWithoutRetryAttempt).isEqualTo(failedWithoutRetry + 1)
        assertThat(retry.metrics.numberOfFailedCallsWithRetryAttempt).isZero()
        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_HTTP_클라이언트가_스스로_한_번_더_보낸다() {
        callee.closesConnectionWithoutAnswering()

        assertQueryFails()

        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsFailure(1)
    }

    @Test
    fun 첫_연결만_끊기면_같은_호출_안에서_주문을_돌려주고_서킷은_성공으로_센다() {
        val order = OrderSummary(ORDER_ID, BUYER_ID, BigDecimal("30000.00"), "PAYING")
        callee.closesFirstConnectionThenAnswers(json(order))

        assertThat(port.findOrder(ORDER_ID)).isEqualTo(order)

        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 답을_보내다_연결이_끊기면_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.breaksOffWhileAnswering()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 연결을_2초까지만_기다린다() {
        assertThat(connectTimeoutOf(port)).isEqualTo(Duration.ofSeconds(2))
    }

    @Test
    fun 추적_id와_사용자_id를_요청_머리말에_싣는다() {
        calleeAnswers(OrderSummary(ORDER_ID, BUYER_ID, BigDecimal("30000.00"), "PAYING"))
        MDC.put("traceId", "trace-1")
        MDC.put("globalTraceId", "global-1")
        MDC.put("userId", "10")

        try {
            port.findOrder(ORDER_ID)
        } finally {
            MDC.clear()
        }

        val request = callee.requests.single()
        assertThat(request.header("X-Trace-Id")).isEqualTo("trace-1")
        assertThat(request.header("X-Global-Trace-Id")).isEqualTo("global-1")
        assertThat(request.header("X-User-Id")).isEqualTo("10")
    }

    private fun json(order: OrderSummary): String =
        """{"code":"SUCCESS","message":"성공","data":{"orderId":${order.orderId},"buyerId":${order.buyerId},""" +
            """"totalAmount":${order.totalAmount.toPlainString()},"status":"${order.status}"}}"""

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        RetryAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        RestTemplateAutoConfiguration::class
    )
    @Import(InternalRestTemplateConfig::class, HttpOrderSummaryQueryAdapter::class)
    class TestConfig {
        @Bean(UNREACHABLE)
        fun unreachableOrderSummaryQueryAdapter(restTemplateBuilder: RestTemplateBuilder): HttpOrderSummaryQueryAdapter =
            HttpOrderSummaryQueryAdapter(HttpQueryCallee.UNREACHABLE_URL, restTemplateBuilder)
    }

    companion object {
        private const val ORDER_PATH = "/internal/api/v1/orders/"
        private const val UNREACHABLE = "unreachableOrderSummaryQueryAdapter"
        private val REACHABLE: String = HttpOrderSummaryQueryAdapter::class.java.name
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
