package com.hoppingmall.order.port

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.config.HttpReadTimeoutConfig
import com.hoppingmall.common.config.InternalRestTemplateConfig
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.client.RestTemplateAutoConfiguration
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistrar
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException

@TestConfiguration(proxyBeanMethods = false)
@ImportAutoConfiguration(
    AopAutoConfiguration::class,
    CircuitBreakerAutoConfiguration::class,
    RetryAutoConfiguration::class,
    JacksonAutoConfiguration::class,
    HttpMessageConvertersAutoConfiguration::class,
    RestTemplateAutoConfiguration::class
)
@Import(
    HttpReadTimeoutConfig::class,
    InternalRestTemplateConfig::class,
    HttpInventoryCommandAdapter::class,
    HttpPaymentCommandAdapter::class
)
class HttpCommandTransport {

    @Bean
    fun inventoryCallee(): HttpCommandCallee = HttpCommandCallee()

    @Bean
    fun paymentCallee(): HttpCommandCallee = HttpCommandCallee()

    @Bean
    fun calleeAddresses(inventoryCallee: HttpCommandCallee, paymentCallee: HttpCommandCallee) = DynamicPropertyRegistrar {
        it.add("services.product-service.url") { inventoryCallee.url }
        it.add("services.payment-service.url") { paymentCallee.url }
    }

    @Bean
    fun portFailureReader(): PortFailureReader = PortFailureReader { thrown ->
        when (thrown) {
            is CallNotPermittedException -> PortFailure(FailureKind.NOT_PERMITTED)
            is ResourceAccessException -> PortFailure(FailureKind.UNREACHABLE)
            is RestClientResponseException ->
                if (thrown.statusCode.is4xxClientError) PortFailure(FailureKind.REFUSED, codeIn(thrown))
                else PortFailure(FailureKind.FAILED)
            else -> PortFailure(FailureKind.NO_CONTENT).also { check(thrown.message.orEmpty().contains("응답 없음")) { thrown } }
        }
    }

    private fun codeIn(answer: RestClientResponseException): String? =
        ObjectMapper().readTree(answer.responseBodyAsString).path("code").textValue()
}
