package com.hoppingmall.common.config

import org.springframework.boot.web.client.RestTemplateCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import java.net.http.HttpTimeoutException
import java.util.concurrent.CancellationException

@Configuration
class HttpReadTimeoutConfig {

    @Bean
    fun readTimeoutRestTemplateCustomizer(): RestTemplateCustomizer =
        RestTemplateCustomizer { restTemplate ->
            restTemplate.interceptors = restTemplate.interceptors + ReadTimeoutInterceptor()
        }

    private class ReadTimeoutInterceptor : ClientHttpRequestInterceptor {
        override fun intercept(
            request: HttpRequest,
            body: ByteArray,
            execution: ClientHttpRequestExecution
        ): ClientHttpResponse =
            try {
                execution.execute(request, body)
            } catch (e: CancellationException) {
                throw HttpTimeoutException("Request timed out").apply { initCause(e) }
            }
    }
}
