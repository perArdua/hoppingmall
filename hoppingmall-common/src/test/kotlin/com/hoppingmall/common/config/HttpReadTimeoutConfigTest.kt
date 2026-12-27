package com.hoppingmall.common.config

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.http.client.HttpClientAutoConfiguration
import org.springframework.boot.autoconfigure.web.client.RestTemplateAutoConfiguration
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.ResourceAccessException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

@DisplayName("HTTP 읽기 제한 시간 초과의 예외")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class HttpReadTimeoutConfigTest {

    private val httpClient: HttpClient = mock()

    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                HttpClientAutoConfiguration::class.java,
                HttpMessageConvertersAutoConfiguration::class.java,
                RestTemplateAutoConfiguration::class.java
            )
        )
        .withBean(ClientHttpRequestFactoryBuilder::class.java, {
            ClientHttpRequestFactoryBuilder { settings ->
                JdkClientHttpRequestFactory(httpClient).apply { setReadTimeout(settings.readTimeout()!!) }
            }
        })
        .withUserConfiguration(InternalRestTemplateConfig::class.java, HttpReadTimeoutConfig::class.java)

    @ParameterizedTest
    @ValueSource(strings = ["internal.service.token=token", "unrelated=value"])
    fun 제한_시간이_되어_응답을_취소하면_시간_초과를_담은_ResourceAccessException을_던진다(property: String) {
        whenever(httpClient.sendAsync(any(), any<HttpResponse.BodyHandler<Any>>())).doReturn(CompletableFuture<HttpResponse<Any>>())

        contextRunner.withPropertyValues(property).run { context ->
            val thrown = catchThrowable { call(context.getBean(RestTemplateBuilder::class.java)) }

            assertThat(thrown).isInstanceOf(ResourceAccessException::class.java)
                .cause().isInstanceOf(HttpTimeoutException::class.java)
                .cause().isInstanceOf(CancellationException::class.java)
        }
    }

    @Test
    fun 취소가_아닌_예외는_시간_초과로_바꾸지_않고_그대로_던진다() {
        val failure = IllegalStateException("closed")
        whenever(httpClient.sendAsync(any(), any<HttpResponse.BodyHandler<Any>>()))
            .doReturn(CompletableFuture.failedFuture<HttpResponse<Any>>(failure))

        contextRunner.run { context ->
            val thrown = catchThrowable { call(context.getBean(RestTemplateBuilder::class.java)) }

            assertThat(thrown).isSameAs(failure)
        }
    }

    @Test
    fun 내부_호출_토큰은_그대로_실어_보낸다() {
        whenever(httpClient.sendAsync(any(), any<HttpResponse.BodyHandler<Any>>())).doReturn(CompletableFuture<HttpResponse<Any>>())

        contextRunner.withPropertyValues("internal.service.token=token").run { context ->
            catchThrowable { call(context.getBean(RestTemplateBuilder::class.java)) }

            val request = argumentCaptor<HttpRequest>()
            verify(httpClient).sendAsync(request.capture(), any<HttpResponse.BodyHandler<Any>>())
            assertThat(request.firstValue.headers().firstValue("X-Internal-Token")).hasValue("token")
        }
    }

    private fun call(builder: RestTemplateBuilder) {
        builder.readTimeout(Duration.ofMillis(50)).build()
            .postForEntity("http://product.test/internal/api/v1/inventory/1/increase", null, Void::class.java)
    }
}
