package com.hoppingmall.order.port

import com.hoppingmall.order.OrderServiceApplication
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.entry
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.http.client.HttpClientAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.client.RestTemplateAutoConfiguration
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.http.client.JdkClientHttpRequestFactory
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture

@DisplayName("읽기 제한 시간에 응답이 취소된 재고 명령을 다시 부르는지")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class HttpInventoryCommandAdapterCancelledResponseTest {

    private val httpClient: HttpClient = mock()

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withInitializer(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
            scanRestTemplateConfigs(context as BeanDefinitionRegistry)
        })
        .withPropertyValues("services.product-service.url=http://product.test")
        .withConfiguration(
            AutoConfigurations.of(
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java,
                HttpClientAutoConfiguration::class.java,
                JacksonAutoConfiguration::class.java,
                HttpMessageConvertersAutoConfiguration::class.java,
                RestTemplateAutoConfiguration::class.java
            )
        )
        .withBean(ClientHttpRequestFactoryBuilder::class.java, {
            ClientHttpRequestFactoryBuilder {
                JdkClientHttpRequestFactory(httpClient).apply { setReadTimeout(Duration.ofMillis(50)) }
            }
        })
        .withUserConfiguration(HttpInventoryCommandAdapter::class.java)

    @Test
    fun 재고_확정은_다시_불러_그_답을_돌려준다() {
        cancelFirstThenAnswer("""{"confirmed":true}""")

        contextRunner.run { context ->
            val confirmed = context.getBean(InventoryCommandPort::class.java).confirmReservations(listOf("rsv-1"))

            assertThat(confirmed).isTrue()
            assertThat(sentRequests(2).map { it.uri().path }.distinct())
                .containsExactly("/internal/api/v1/inventory/reservations/batch-confirm")
        }
    }

    @Test
    fun 배치_예약은_같은_요청_키로_다시_보내고_그_답을_돌려준다() {
        cancelFirstThenAnswer("""{"100":"rsv-100"}""")

        contextRunner.run { context ->
            val reservations = context.getBean(InventoryCommandPort::class.java).batchReserveStock(listOf(100L to 1))

            assertThat(reservations).containsExactly(entry(100L, "rsv-100"))
            val keys = sentRequests(2).map { it.headers().firstValue("X-Reservation-Request-Key").orElse("") }
            assertThat(keys[0]).isNotBlank()
            assertThat(keys[1]).isEqualTo(keys[0])
        }
    }

    private fun cancelFirstThenAnswer(json: String) {
        val answer: HttpResponse<Any> = mock {
            on { statusCode() } doReturn 200
            on { headers() } doReturn HttpHeaders.of(mapOf("Content-Type" to listOf("application/json"))) { _, _ -> true }
            on { body() } doReturn json.byteInputStream()
        }
        whenever(httpClient.sendAsync(any(), any<HttpResponse.BodyHandler<Any>>()))
            .doReturn(CompletableFuture(), CompletableFuture.completedFuture(answer))
    }

    private fun sentRequests(expected: Int): List<HttpRequest> {
        val requests = argumentCaptor<HttpRequest>()
        verify(httpClient, times(expected)).sendAsync(requests.capture(), any<HttpResponse.BodyHandler<Any>>())
        return requests.allValues
    }

    private fun scanRestTemplateConfigs(registry: BeanDefinitionRegistry) {
        val scanned = OrderServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !REST_TEMPLATE_CONFIG.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val REST_TEMPLATE_CONFIG = Regex(""".+\.common\.config\.(HttpReadTimeout|InternalRestTemplate)Config""")
    }
}
