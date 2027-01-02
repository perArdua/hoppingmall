package com.hoppingmall.common.alert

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
import org.testcontainers.utility.MountableFile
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

@DisplayName("Grafana 경보 규칙")
@DisplayNameGeneration(ReplaceUnderscores::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("every-module")
class AlertRuleTest {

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
    fun gRPC_경보의_식이_쓰는_지표와_이름표가_실제로_나간다() {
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
    fun 모든_규칙은_한_시점의_값에_임계값을_건다() {
        assertThat(rules()).allSatisfy { rule ->
            val model = (rule["data"] as List<*>).map { it as Map<*, *> }.single { it["refId"] == "A" }["model"] as Map<*, *>
            assertThat(model["instant"]).describedAs("${rule["uid"]}").isEqualTo(true)
            assertThat(model["range"]).describedAs("${rule["uid"]}").isEqualTo(false)
        }
    }

    @Test
    fun 발행_막힘_규칙의_시간_범위는_오래_이어진_장애에서_실패가_기록되는_간격보다_길다() {
        val expression = ((rules().single { it["uid"] == "outbox-publish-blocked" }["data"] as List<*>)
            .map { it as Map<*, *> }.single { it["refId"] == "A" }["model"] as Map<*, *>)["expr"].toString()

        val windows = Regex("\\[(\\d+)m]").findAll(expression).map { Duration.ofMinutes(it.groupValues[1].toLong()) }.toList()

        assertThat(windows).hasSize(2).allSatisfy { assertThat(it).isGreaterThan(LONGEST_GAP_BETWEEN_BROKER_FAILURES) }
    }

    @Test
    fun 모든_규칙은_실제_Grafana에서_문제가_있는_대상에만_경보가_된다() {
        assertThat(EXPECTED.keys).containsExactlyInAnyOrderElementsOf(rules().map { it["uid"].toString() })
        val started = System.nanoTime()
        val seconds = { (System.nanoTime() - started) / 1_000_000_000 }
        val targets = mapOf(
            GRPC_JOB to ::scrape,
            BROKEN to { serviceMetrics(BROKEN, seconds()) },
            STRAINED to { serviceMetrics(STRAINED, seconds()) },
            HEALTHY_AGAIN to { serviceMetrics(HEALTHY_AGAIN, seconds()) },
            DOWN to { null }
        )

        Monitoring(targets, rules().associate { it["title"].toString() to it["uid"].toString() }).use { monitoring ->
            Traffic().use { assertThat(monitoring.awaitStates(EXPECTED)).isEqualTo(EXPECTED) }
        }
    }

    private fun scrape(): String = context.getBean(PrometheusMeterRegistry::class.java).scrape()

    private fun seriesOf(scrape: String, method: MethodDescriptor<*, *>): List<String> =
        scrape.lines().filter { it.startsWith("grpc_server_call_duration_seconds") && it.contains("grpc_method=\"${method.fullMethodName}\"") }

    private fun call(method: MethodDescriptor<String, String>) {
        try {
            ClientCalls.blockingUnaryCall(channel, method, CallOptions.DEFAULT.withDeadlineAfter(20, TimeUnit.SECONDS), "요청")
        } catch (e: StatusRuntimeException) {
            assertThat(e.status.code).isIn(Status.Code.INTERNAL, Status.Code.UNIMPLEMENTED, Status.Code.UNAUTHENTICATED)
        }
    }

    private fun rules(): List<Map<*, *>> =
        (Yaml().load<Map<String, Any>>(ALERTS.readText())["groups"] as List<*>)
            .flatMap { (it as Map<*, *>)["rules"] as List<*> }
            .map { it as Map<*, *> }

    private fun serviceMetrics(job: String, seconds: Long): String {
        val broken = job == BROKEN
        val strained = job == STRAINED
        val statuses = if (broken) mapOf("200" to 4, "404" to 4, "500" to 2) else mapOf("200" to 10)
        val slowest = if (broken) 10 else if (strained) 4 else 1
        val requests = statuses.flatMap { (status, perSecond) ->
            listOf(1, 3, 4, 5, 10).map { le ->
                "http_server_requests_seconds_bucket{uri=\"/orders\",status=\"$status\",le=\"$le.0\"} ${if (le >= slowest) perSecond * seconds else 0}"
            } + "http_server_requests_seconds_bucket{uri=\"/orders\",status=\"$status\",le=\"+Inf\"} ${perSecond * seconds}" +
                "http_server_requests_seconds_count{status=\"$status\"} ${perSecond * seconds}"
        }
        val notAnswerTimes = listOf("/api/v1/notifications/subscribe", "/error", "/actuator/prometheus").flatMap { uri ->
            listOf("30.0" to 0, "+Inf" to 5 * seconds).map { (le, count) ->
                "http_server_requests_seconds_bucket{uri=\"$uri\",status=\"200\",le=\"$le\"} $count"
            }
        }
        val others = listOf(
            "jvm_memory_used_bytes{area=\"heap\",id=\"G1 Old Gen\"} ${if (broken) 97 else if (strained) 90 else 50}",
            "jvm_memory_max_bytes{area=\"heap\",id=\"G1 Old Gen\"} 100",
            "jvm_memory_used_bytes{area=\"heap\",id=\"G1 Eden Space\"} 99",
            "jvm_memory_max_bytes{area=\"heap\",id=\"G1 Eden Space\"} -1",
            "jvm_gc_pause_seconds_sum{action=\"end of minor GC\"} ${if (broken) seconds * 0.8 else seconds * 0.01}",
            "kafka_consumergroup_lag{consumergroup=\"$job\",topic=\"payment\"} ${if (broken) 20_000 else if (strained) 5_000 else 10}",
            "redis_memory_used_bytes 90",
            "redis_memory_max_bytes ${if (broken) 100 else 0}",
            "redis_evicted_keys_total ${if (broken) seconds else 7}",
            "hikaricp_connections_pending{pool=\"main\"} ${if (broken) 3 else 0}",
            "dlq_message_saved_count_total ${if (broken) seconds else 7}",
            "payment_failed_count_total ${if (broken) seconds else 7}",
            "outbox_event_published_count_total ${if (broken) 1_000_000 else if (strained) 1_000 else seconds * 10}",
            "outbox_broker_failure_count_total ${if (broken) 7 else seconds / SECONDS_BETWEEN_BROKER_FAILURES}",
            "outbox_event_failed_count_total ${if (broken) seconds * 5 else 1_000_000}",
            "order_payment_return_oldest_age_seconds ${if (broken) 1_860 else if (strained) 1_740 else 0}",
            "inventory_linkcheck_queue_oldest_age_seconds ${if (broken) 330 else if (strained) 270 else 5}",
            "order_stock_confirmation_oldest_age_seconds ${if (broken) 1_860 else if (strained) 360 else 240}",
            "invariant_violation_count{inv=\"INV-1\",severity=\"CRITICAL\"} ${if (broken) 1 else 0}",
            "invariant_violation_count{inv=\"INV-12\",severity=\"WARN\"} ${if (broken) 1 else 0}",
            "invariant_violation_count{inv=\"INV-17\",severity=\"WARN\"} 0",
            "invariant_violation_count{inv=\"INV-18\",severity=\"WARN\"} ${if (broken) 1 else 0}",
            "invariant_violation_count{inv=\"INV-20\",severity=\"WARN\"} ${if (broken) 1 else 0}",
            "invariant_violation_count{inv=\"INV-21\",severity=\"WARN\"} ${if (broken) 1 else 0}"
        )
        return (requests + notAnswerTimes + others).joinToString("\n", postfix = "\n")
    }

    private inner class Traffic : AutoCloseable {
        private val workers = Executors.newScheduledThreadPool(8)

        init {
            workers.scheduleAtFixedRate({ call(HEALTHY) }, 0, 10, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(FAILING) }, 0, 1_000, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(UNKNOWN_METHOD) }, 0, 1_000, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(UNTRUSTED) }, 0, 1_000, TimeUnit.MILLISECONDS)
            workers.scheduleAtFixedRate({ call(SLOW) }, 0, 1_000, TimeUnit.MILLISECONDS)
        }

        override fun close() {
            workers.shutdownNow()
        }
    }

    private class Monitoring(targets: Map<String, () -> String?>, private val uidByTitle: Map<String, String>) : AutoCloseable {
        private val metrics = HttpServer.create(InetSocketAddress(0), 0).apply {
            targets.forEach { (job, scrape) ->
                createContext("/$job") { exchange ->
                    val metrics = scrape()
                    val body = metrics.orEmpty().toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/plain; version=0.0.4")
                    exchange.sendResponseHeaders(if (metrics == null) 503 else 200, if (body.isEmpty()) -1 else body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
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
                .withCopyToContainer(Transferable.of(scrapeConfig(targets.keys, metrics.address.port)), "/etc/prometheus/prometheus.yml")
                .waitingFor(Wait.forHttp("/-/ready").forPort(9090))
            grafana = GenericContainer(GRAFANA)
                .withNetwork(network)
                .withExposedPorts(3000)
                .withCopyFileToContainer(MountableFile.forHostPath(ALERTS.absolutePath), "/etc/grafana/provisioning/alerting/alerts.yml")
                .withCopyToContainer(Transferable.of(DATASOURCE), "/etc/grafana/provisioning/datasources/datasources.yml")
                .withEnv("GF_AUTH_ANONYMOUS_ENABLED", "true")
                .withEnv("GF_AUTH_ANONYMOUS_ORG_ROLE", "Admin")
                .waitingFor(Wait.forHttp("/api/health").forPort(3000))
                .withStartupTimeout(Duration.ofMinutes(3))
            prometheus.start()
            grafana.start()
        }

        fun awaitStates(expected: Map<String, Set<String>>): Map<String, Set<String>> {
            val deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos()
            var states: Map<String, Set<String>> = emptyMap()
            while (states != expected && System.nanoTime() < deadline) {
                Thread.sleep(2_000)
                val evaluated = evaluatedRules()
                assertThat(evaluated.associate { uidOf(it) to it.path("lastError").asText("") }.filterValues { it.isNotEmpty() })
                    .describedAs("평가 오류")
                    .isEmpty()
                states = evaluated.associate { uidOf(it) to breaching(it) }
            }
            return states
        }

        private fun uidOf(rule: JsonNode): String = uidByTitle.getValue(rule.path("name").asText())

        private fun evaluatedRules(): List<JsonNode> {
            val url = "http://${grafana.host}:${grafana.getMappedPort(3000)}/api/prometheus/grafana/api/v1/rules"
            val body = http.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString()).body()
            return ObjectMapper().readTree(body).path("data").path("groups").flatMap { it.path("rules") }
        }

        private fun breaching(rule: JsonNode): Set<String> = rule.path("alerts")
            .filter { it.path("state").asText().startsWith("Pending") || it.path("state").asText().startsWith("Alerting") }
            .map { alert -> TARGET_LABELS.mapNotNull { alert.path("labels").path(it).textValue() }.joinToString(" ") }
            .toSet()

        override fun close() {
            grafana.stop()
            prometheus.stop()
            network.close()
            metrics.stop(0)
        }

        private fun scrapeConfig(jobs: Set<String>, port: Int): String =
            "global:\n  scrape_interval: 2s\nscrape_configs:\n" + jobs.joinToString("") {
                "  - job_name: '$it'\n    metrics_path: '/$it'\n    static_configs:\n      - targets: ['host.testcontainers.internal:$port']\n"
            }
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
            .addMethod(UNTRUSTED, ServerCalls.asyncUnaryCall { _, observer -> observer.onError(Status.UNAUTHENTICATED.asRuntimeException()) })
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
        const val GRPC_JOB = "product-service"
        const val BROKEN = "order-service"
        const val STRAINED = "notification-service"
        const val HEALTHY_AGAIN = "user-service"
        const val DOWN = "payment-service"
        const val SECONDS_BETWEEN_BROKER_FAILURES = 60
        val LONGEST_GAP_BETWEEN_BROKER_FAILURES: Duration = Duration.ofSeconds(155)
        val TARGET_LABELS = listOf("job", "grpc_method", "consumergroup", "inv")
        const val PROMETHEUS = "prom/prometheus:v3.1.0"
        const val GRAFANA = "grafana/grafana:11.6.0"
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
        val UNTRUSTED = method("UntrustedCommand")
        val SLOW = method("SlowCommand")
        val UNKNOWN_METHOD = method("NotServedYet")
        val EXPECTED = mapOf(
            "error-rate-high" to setOf(BROKEN),
            "latency-p95-high" to setOf(BROKEN, STRAINED),
            "latency-p99-high" to setOf(BROKEN),
            "grpc-error-rate-high" to setOf(FAILING, UNKNOWN_METHOD, UNTRUSTED).map { "$GRPC_JOB ${it.fullMethodName}" }.toSet(),
            "grpc-latency-high" to setOf("$GRPC_JOB ${SLOW.fullMethodName}"),
            "dlq-messages-detected" to setOf(BROKEN),
            "service-down" to setOf(DOWN),
            "client-error-rate-high" to setOf(BROKEN),
            "jvm-heap-warning" to setOf(BROKEN, STRAINED),
            "jvm-heap-critical" to setOf(BROKEN),
            "gc-pressure-high" to setOf(BROKEN),
            "kafka-lag-warning" to setOf(BROKEN, STRAINED),
            "kafka-lag-critical" to setOf(BROKEN),
            "redis-memory-high" to setOf(BROKEN),
            "redis-eviction" to setOf(BROKEN),
            "hikaricp-exhaustion" to setOf(BROKEN),
            "outbox-failure-rate" to setOf(BROKEN),
            "outbox-publish-blocked" to setOf(STRAINED),
            "payment-failure-spike" to setOf(BROKEN),
            "payment-return-overdue" to setOf(BROKEN),
            "reservation-link-check-behind" to setOf(BROKEN),
            "stock-confirmation-delayed" to setOf(BROKEN, STRAINED),
            "stock-confirmation-overdue" to setOf(BROKEN),
            "invariant-critical-violation" to setOf(""),
            "invariant-stalled-warning" to setOf("INV-18", "INV-20", "INV-21")
        )

        fun method(name: String): MethodDescriptor<String, String> =
            MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
                .build()
    }
}
