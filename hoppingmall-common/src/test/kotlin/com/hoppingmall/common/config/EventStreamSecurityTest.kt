package com.hoppingmall.common.config

import com.hoppingmall.common.GlobalExceptionHandler
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@DisplayName("인증이 필요한 이벤트 스트림의 종료")
@DisplayNameGeneration(ReplaceUnderscores::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventStreamSecurityTest {

    private val proof = UUID.randomUUID().toString()
    private lateinit var context: ServletWebServerApplicationContext

    @BeforeAll
    fun startServer() {
        context = SpringApplicationBuilder(StreamingServer::class.java)
            .run("--server.port=0", "--server.address=127.0.0.1", "--gateway.identity.secret=$proof") as ServletWebServerApplicationContext
    }

    @AfterAll
    fun stopServer() {
        context.close()
    }

    @ParameterizedTest
    @ValueSource(strings = ["/completed", "/timed-out", "/admin/completed"])
    fun 서버가_끝내거나_제한_시간이_지난_스트림은_오류로_세지_않는다(path: String) {
        val response = get(path, "X-User-Id" to "7", "x-user-role" to "ADMIN")

        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.body()).contains("connected")
        await().untilAsserted { assertThat(counted(path)).singleElement().satisfies({ assertThat(it).contains("status=\"200\"") }) }
        await().during(Duration.ofMillis(500)).untilAsserted { assertThat(counted("/error")).isEmpty() }
    }

    @Test
    fun 신원이_없는_요청과_권한이_없는_요청은_스트림을_열지_못한다() {
        assertThat(get("/completed").statusCode()).isEqualTo(403)
        assertThat(get("/admin/completed", "X-User-Id" to "7", "x-user-role" to "BUYER").statusCode()).isEqualTo(403)
    }

    private fun get(path: String, vararg headers: Pair<String, String>): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${context.webServer.port}$path"))
            .timeout(Duration.ofSeconds(20))
            .header(GatewayHeaderAuthenticationFilter.IDENTITY_PROOF_HEADER, proof)
        headers.forEach { (name, value) -> request.header(name, value) }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun counted(uri: String): List<String> =
        context.getBean(PrometheusMeterRegistry::class.java).scrape().lines()
            .filter { it.startsWith("http_server_requests_seconds_count{") && it.contains("uri=\"$uri\"") }

    @ImportAutoConfiguration(
        PropertyPlaceholderAutoConfiguration::class,
        ServletWebServerFactoryAutoConfiguration::class,
        DispatcherServletAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        WebMvcAutoConfiguration::class,
        ErrorMvcAutoConfiguration::class,
        SecurityAutoConfiguration::class,
        SecurityFilterAutoConfiguration::class,
        MetricsAutoConfiguration::class,
        CompositeMeterRegistryAutoConfiguration::class,
        PrometheusMetricsExportAutoConfiguration::class,
        ObservationAutoConfiguration::class,
        WebMvcObservationAutoConfiguration::class
    )
    @Import(StreamingSecurityConfig::class, GatewayHeaderAuthenticationFilter::class, GlobalExceptionHandler::class, StreamController::class)
    class StreamingServer

    @EnableWebSecurity
    class StreamingSecurityConfig(filter: GatewayHeaderAuthenticationFilter) : BaseSecurityConfig(filter, null) {

        @Bean
        fun securityFilterChain(http: HttpSecurity): SecurityFilterChain = configureBase(http).build()

        override fun configureServiceEndpoints(
            auth: AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry
        ) {
            auth.requestMatchers("/admin/**").hasRole("ADMIN")
        }
    }

    @RestController
    class StreamController {

        @GetMapping("/completed", "/admin/completed", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
        fun completed(): SseEmitter = opened(20_000).also {
            CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS).execute(it::complete)
        }

        @GetMapping("/timed-out", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
        fun timedOut(): SseEmitter = opened(300)

        private fun opened(timeoutMillis: Long): SseEmitter =
            SseEmitter(timeoutMillis).also { it.send(SseEmitter.event().name("connect").data("connected")) }
    }
}
