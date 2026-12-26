package com.hoppingmall.settlement.port

import com.hoppingmall.common.config.InternalRestTemplateConfig
import com.hoppingmall.settlement.config.ServiceClientCircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.retry.RetryRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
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
import org.springframework.context.annotation.Import
import org.springframework.test.util.AopTestUtils
import org.springframework.web.client.ResourceAccessException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class HttpSettlementQueryContext : AutoCloseable {

    val callee = HttpQueryCallee()

    private val context: ConfigurableApplicationContext = SpringApplicationBuilder(TestConfig::class.java)
        .web(WebApplicationType.NONE)
        .run("--services.order-service.url=${callee.url}", "--services.user-service.url=${callee.url}")

    val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    private val retryRegistry: RetryRegistry = context.getBean(RetryRegistry::class.java)

    fun <T : Any> port(adapterType: Class<T>, unreachableAdapter: String): T =
        context.getBean(if (callee.reachable) adapterType.name else unreachableAdapter, adapterType)

    fun periodQuestionsAsked(path: String): List<PeriodQuestion> = callee.requests.map { request ->
        assertThat(request.method).isEqualTo("GET")
        assertThat(request.uri.path).isEqualTo(path)
        val asked = request.uri.query.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
        assertThat(asked.keys).containsExactlyInAnyOrder("sellerId", "startDate", "endDate")
        PeriodQuestion(
            asked.getValue("sellerId").toLong(),
            LocalDateTime.parse(asked.getValue("startDate"), DateTimeFormatter.ISO_DATE_TIME),
            LocalDateTime.parse(asked.getValue("endDate"), DateTimeFormatter.ISO_DATE_TIME)
        )
    }

    fun <T : Any> assertRetryIsConfiguredButNeverFires(retryName: String, port: T, ask: (T) -> Unit) {
        val retry = retryRegistry.retry(retryName)
        val failedWithoutRetry = retry.metrics.numberOfFailedCallsWithoutRetryAttempt

        val seenByCaller = catchThrowable { ask(port) }
        val thrownByAdapter = catchThrowable { ask(AopTestUtils.getUltimateTargetObject(port)) }

        assertThat(retry.retryConfig.maxAttempts).isEqualTo(3)
        assertThat(thrownByAdapter).isInstanceOf(ResourceAccessException::class.java)
        assertThat(retry.retryConfig.exceptionPredicate.test(thrownByAdapter)).isTrue()
        assertThat(retry.retryConfig.exceptionPredicate.test(seenByCaller)).isFalse()
        assertThat(retry.metrics.numberOfFailedCallsWithoutRetryAttempt).isEqualTo(failedWithoutRetry + 1)
        assertThat(retry.metrics.numberOfFailedCallsWithRetryAttempt).isZero()
    }

    override fun close() {
        context.close()
        callee.close()
    }

    @ImportAutoConfiguration(
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        RetryAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        RestTemplateAutoConfiguration::class
    )
    @Import(
        InternalRestTemplateConfig::class,
        ServiceClientCircuitBreakerConfig::class,
        HttpOrderItemQueryAdapter::class,
        HttpRefundQueryAdapter::class,
        HttpSellerQueryAdapter::class
    )
    class TestConfig {
        @Bean(UNREACHABLE_ORDER_ITEMS)
        fun unreachableOrderItemQueryAdapter(restTemplateBuilder: RestTemplateBuilder): HttpOrderItemQueryAdapter =
            HttpOrderItemQueryAdapter(HttpQueryCallee.UNREACHABLE_URL, restTemplateBuilder)

        @Bean(UNREACHABLE_REFUNDS)
        fun unreachableRefundQueryAdapter(restTemplateBuilder: RestTemplateBuilder): HttpRefundQueryAdapter =
            HttpRefundQueryAdapter(HttpQueryCallee.UNREACHABLE_URL, restTemplateBuilder)

        @Bean(UNREACHABLE_SELLER)
        fun unreachableSellerQueryAdapter(restTemplateBuilder: RestTemplateBuilder): HttpSellerQueryAdapter =
            HttpSellerQueryAdapter(HttpQueryCallee.UNREACHABLE_URL, restTemplateBuilder)
    }

    companion object {
        const val UNREACHABLE_ORDER_ITEMS = "unreachableOrderItemQueryAdapter"
        const val UNREACHABLE_REFUNDS = "unreachableRefundQueryAdapter"
        const val UNREACHABLE_SELLER = "unreachableSellerQueryAdapter"
    }
}
