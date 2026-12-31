package com.hoppingmall.common.grpc

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.ClientCalls
import io.grpc.stub.ServerCalls
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerMetricAutoConfiguration
import net.devh.boot.grpc.server.event.GrpcServerStartedEvent
import net.devh.boot.grpc.server.service.GrpcService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationListener
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.testcontainers.Testcontainers
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.yaml.snakeyaml.Yaml
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("gRPC 호출의 오류와 지연을 보는 경보")
@DisplayNameGeneration(ReplaceUnderscores::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("every-module")
class GrpcAlertRuleTest {

    private val port = AtomicInteger()
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var channel: ManagedChannel

    @BeforeAll
    fun startServer() {
        context = SpringApplicationBuilder(MeasuredServer::class.java)
            .web(WebApplicationType.NONE)
            .listeners(ApplicationListener<GrpcServerStartedEvent> { port.set(it.port) })
            .run("--grpc.server.address=127.0.0.1", "--grpc.server.port=0")
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", port.get()).usePlaintext().build()
    }

    @AfterAll
    fun stopServer() {
        channel.shutdownNow()
        context.close()
    }

    @Test
    fun 경보의_식이_쓰는_지표와_이름표가_실제로_나간다() {
        call(HEALTHY)
        call(FAILING)
        call(UNKNOWN_METHOD)

        val scrape = scrape()

        assertThat(scrape).contains("grpc_server_call_duration_seconds_count{", "grpc_server_call_duration_seconds_bucket{")
        assertThat(seriesOf(scrape, HEALTHY)).anySatisfy { assertThat(it).contains("grpc_status=\"OK\"", "le=\"2.0\"") }
        assertThat(seriesOf(scrape, FAILING)).anySatisfy { assertThat(it).contains("grpc_status=\"INTERNAL\"") }
        assertThat(seriesOf(scrape, UNKNOWN_METHOD)).anySatisfy { assertThat(it).contains("grpc_status=\"UNIMPLEMENTED\"") }
    }

    @Test
    fun gRPC_경보는_두_개이고_한_시점의_값에_임계값을_건다() {
        assertThat(grpcRules().map { it["uid"] }).containsExactlyInAnyOrder(ERROR_RULE, LATENCY_RULE)
        assertThat(grpcRules()).allSatisfy { rule ->
            val model = (rule["data"] as List<*>).map { it as Map<*, *> }.single { it["refId"] == "A" }["model"] as Map<*, *>
            assertThat(model["instant"]).isEqualTo(true)
            assertThat(model["range"]).isEqualTo(false)
        }
    }

    @Test
    fun 실제_Grafana에서_조회가_많아도_실패하는_명령과_느린_명령만_경보가_된다() {
        Monitoring(::scrape).use { monitoring ->
            Traffic().use {
                val states = monitoring.awaitStates()

                assertThat(states.getValue(ERROR_RULE)).describedAs("오류 경보").isEqualTo(
                    mapOf(FAILING.fullMethodName to true, UNKNOWN_METHOD.fullMethodName to true)
                )
                assertThat(states.getValue(LATENCY_RULE)).describedAs("지연 경보").isEqualTo(mapOf(SLOW.fullMethodName to true))
            }
        }
    }

    @Test
    fun 임시_확인_규칙마다_평가_결과를_찍는다() {
        val old = ALERTS.readText().replace("\r\n", "\n").replace("              instant: true\n              range: false\n", "")
        Monitoring(::scrape, old).use { monitoring ->
            Traffic().use {
                Thread.sleep(150_000)
                monitoring.printEvery()
            }
        }
    }

    private fun scrape(): String = context.getBean(PrometheusMeterRegistry::class.java).scrape()

    private fun seriesOf(scrape: String, method: MethodDescriptor<*, *>): List<String> =
        scrape.lines().filter { it.startsWith("grpc_server_call_duration_seconds") && it.contains("grpc_method=\"${method.fullMethodName}\"") }

    private fun call(method: MethodDescriptor<String, String>) {
        try {
            ClientCalls.blockingUnaryCall(channel, method, CallOptions.DEFAULT.withDeadlineAfter(20, TimeUnit.SECONDS), "요청")
        } catch (e: StatusRuntimeException) {
            assertThat(e.status.code).isIn(Status.Code.INTERNAL, Status.Code.UNIMPLEMENTED)
        }
    }

    private fun grpcRules(): List<Map<*, *>> =
        (Yaml().load<Map<String, Any>>(ALERTS.readText())["groups"] as List<*>)
            .flatMap { (it as Map<*, *>)["rules"] as List<*> }
            .map { it as Map<*, *> }
            .filter { it["uid"].toString().startsWith("grpc-") }

    private inner class Traffic : AutoCloseable {
        private val workers = Executors.newScheduledThreadPool(8)

        init {
            workers.scheduleAtFixedRate({ call(HEALTHY) }, 0, 10, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(FAILING) }, 0, 1_000, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(UNKNOWN_METHOD) }, 0, 1_000, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(SLOW) }, 0, 1_000, TimeUnit.MILLISECONDS)
        }

        override fun close() {
            workers.shutdownNow()
        }
    }

    private class Monitoring(scrape: () -> String, alerts: String = ALERTS.readText()) : AutoCloseable {
        private val metrics = HttpServer.create(InetSocketAddress(0), 0).apply {
            createContext("/metrics") { exchange ->
                val body = scrape().toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/plain; version=0.0.4")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        private val network = Network.newNetwork()
        private val prometheus: GenericContainer<*>
        private val grafana: GenericContainer<*>
        private val http = HttpClient.newHttpClient()

        init {
            Testcontainers.exposeHostPorts(metrics.address.port)
            prometheus = GenericContainer(PROMETHEUS)
                .withNetwork(network)
                .withNetworkAliases("prometheus")
                .withExposedPorts(9090)
                .withCopyToContainer(Transferable.of(scrapeConfig(metrics.address.port)), "/etc/prometheus/prometheus.yml")
                .waitingFor(Wait.forHttp("/-/ready").forPort(9090))
            grafana = GenericContainer(GRAFANA)
                .withNetwork(network)
                .withExposedPorts(3000)
                .withCopyToContainer(Transferable.of(alerts), "/etc/grafana/provisioning/alerting/alerts.yml")
                .withCopyToContainer(Transferable.of(DATASOURCE), "/etc/grafana/provisioning/datasources/datasources.yml")
                .withEnv("GF_AUTH_ANONYMOUS_ENABLED", "true")
                .withEnv("GF_AUTH_ANONYMOUS_ORG_ROLE", "Admin")
                .waitingFor(Wait.forHttp("/api/health").forPort(3000))
                .withStartupTimeout(Duration.ofMinutes(3))
            prometheus.start()
            grafana.start()
        }

        fun awaitStates(): Map<String, Map<String, Boolean>> {
            val deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos()
            var last: List<JsonNode> = emptyList()
            while (System.nanoTime() < deadline) {
                last = rules()
                assertThat(last.map { it.path("lastError").asText("") }).describedAs("평가 오류").allSatisfy { assertThat(it).isEmpty() }
                val states = RULE_NAMES.mapValues { (_, name) -> last.filter { it.path("name").asText() == name }.flatMap(::breaching).toMap() }
                if (states.getValue(ERROR_RULE).size >= 2 && states.getValue(LATENCY_RULE).isNotEmpty()) return states
                Thread.sleep(2_000)
            }
            error("경보가 되지 않았습니다: $last")
        }

        fun printEvery() {
            val url = "http://${grafana.host}:${grafana.getMappedPort(3000)}/api/prometheus/grafana/api/v1/rules"
            val body = http.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString()).body()
            ObjectMapper().readTree(body).path("data").path("groups").flatMap { it.path("rules") }.forEach {
                println("PROBE ${it.path("name").asText()} | ${it.path("health").asText()} | ${it.path("lastError").asText("")} | ${it.path("alerts").map { a -> a.path("state").asText() }}")
            }
        }

        private fun rules(): List<JsonNode> {
            val url = "http://${grafana.host}:${grafana.getMappedPort(3000)}/api/prometheus/grafana/api/v1/rules"
            val body = http.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString()).body()
            return ObjectMapper().readTree(body).path("data").path("groups").flatMap { it.path("rules") }
                .filter { it.path("name").asText() in RULE_NAMES.values }
        }

        private fun breaching(rule: JsonNode): List<Pair<String, Boolean>> = rule.path("alerts")
            .filter { it.path("state").asText().startsWith("Pending") || it.path("state").asText().startsWith("Alerting") }
            .map { it.path("labels").path("grpc_method").asText() to (it.path("labels").path("job").asText() == JOB) }

        override fun close() {
            grafana.stop()
            prometheus.stop()
            network.close()
            metrics.stop(0)
        }

        private fun scrapeConfig(port: Int): String = """
            global:
              scrape_interval: 2s
            scrape_configs:
              - job_name: '$JOB'
                metrics_path: '/metrics'
                static_configs:
                  - targets: ['host.testcontainers.internal:$port']
        """.trimIndent()
    }

    @ImportAutoConfiguration(
        GrpcServerAutoConfiguration::class,
        GrpcServerFactoryAutoConfiguration::class,
        GrpcServerMetricAutoConfiguration::class
    )
    class MeasuredServer {

        @Bean
        fun prometheusMeterRegistry(): PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

        @Bean
        @GrpcService
        fun measuredService(): MeasuredService = MeasuredService()
    }

    class MeasuredService : BindableService {
        override fun bindService(): ServerServiceDefinition = ServerServiceDefinition.builder(SERVICE)
            .addMethod(HEALTHY, ServerCalls.asyncUnaryCall { _, observer -> observer.onNext("답"); observer.onCompleted() })
            .addMethod(FAILING, ServerCalls.asyncUnaryCall { _, observer -> observer.onError(Status.INTERNAL.asRuntimeException()) })
            .addMethod(SLOW, ServerCalls.asyncUnaryCall { _, observer ->
                Thread.sleep(3_000)
                observer.onNext("답")
                observer.onCompleted()
            })
            .build()
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    private companion object {
        const val SERVICE = "test.MeasuredService"
        const val JOB = "product-service"
        const val ERROR_RULE = "grpc-error-rate-high"
        const val LATENCY_RULE = "grpc-latency-high"
        const val PROMETHEUS = "prom/prometheus:v3.1.0"
        const val GRAFANA = "grafana/grafana:11.6.0"
        val RULE_NAMES = mapOf(ERROR_RULE to "gRPC Error Rate > 5%", LATENCY_RULE to "gRPC Calls Slower Than 2s > 5%")
        val ALERTS = File("../docker/grafana/provisioning/alerting/alerts.yml")
        val DATASOURCE = """
            apiVersion: 1
            datasources:
              - name: Prometheus
                type: prometheus
                uid: prometheus
                access: proxy
                url: http://prometheus:9090
        """.trimIndent()
        val HEALTHY = method("Query")
        val FAILING = method("FailingCommand")
        val SLOW = method("SlowCommand")
        val UNKNOWN_METHOD = method("NotServedYet")

        fun method(name: String): MethodDescriptor<String, String> =
            MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
                .build()
    }
}
