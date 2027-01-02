package com.hoppingmall.common.config

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@DisplayName("HTTP 응답 지연 구간 지표")
@DisplayNameGeneration(ReplaceUnderscores::class)
class HttpLatencyMetricsTest {

    @ParameterizedTest
    @ValueSource(classes = [WithBootMetric::class, WithoutBootMetric::class])
    fun 요청은_경보_기준인_3초와_5초_구간을_가진_지표로_한_번만_센다(server: Class<*>) {
        val context = SpringApplicationBuilder(server)
            .run("--server.port=0", "--server.address=127.0.0.1") as ServletWebServerApplicationContext
        context.use {
            get(context, "/orders/1")
            get(context, "/orders/2")

            await().untilAsserted {
                assertThat(series(context, "bucket")).anySatisfy { assertThat(it).contains("le=\"3.0\"").endsWith(" 2") }
                assertThat(series(context, "bucket")).anySatisfy { assertThat(it).contains("le=\"5.0\"").endsWith(" 2") }
                assertThat(series(context, "count")).singleElement().satisfies({ assertThat(it).contains("status=\"200\"").endsWith(" 2") })
            }
        }
    }

    private fun get(context: ServletWebServerApplicationContext, path: String) {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${context.webServer.port}$path")).build()
        assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200)
    }

    private fun series(context: ServletWebServerApplicationContext, kind: String): List<String> =
        context.getBean(PrometheusMeterRegistry::class.java).scrape().lines()
            .filter { it.startsWith("http_server_requests_seconds_$kind{") && it.contains("uri=\"/orders/{id}\"") }

    @ImportAutoConfiguration(
        ServletWebServerFactoryAutoConfiguration::class,
        DispatcherServletAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        WebMvcAutoConfiguration::class,
        MetricsAutoConfiguration::class,
        CompositeMeterRegistryAutoConfiguration::class,
        PrometheusMetricsExportAutoConfiguration::class
    )
    @Import(MetricsConfig::class, MeasuredController::class)
    class WithoutBootMetric

    @ImportAutoConfiguration(ObservationAutoConfiguration::class, WebMvcObservationAutoConfiguration::class)
    @Import(WithoutBootMetric::class)
    class WithBootMetric

    @RestController
    class MeasuredController {

        @GetMapping("/orders/{id}")
        fun order(@PathVariable("id") id: Long): String = "주문 $id"
    }
}
