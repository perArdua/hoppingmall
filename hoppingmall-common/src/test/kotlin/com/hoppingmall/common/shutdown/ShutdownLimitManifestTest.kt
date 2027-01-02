package com.hoppingmall.common.shutdown

import org.apache.catalina.core.StandardContext
import org.apache.tomcat.util.net.NioEndpoint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.convert.DurationStyle
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.time.Duration

@DisplayName("종료 단계의 합과 배포 설정의 종료 시간")
@DisplayNameGeneration(ReplaceUnderscores::class)
@Tag("every-module")
class ShutdownLimitManifestTest {

    private val root = File("..")
    private val modules = checkNotNull(root.listFiles()).filter { it.resolve("src/main/resources").isDirectory }

    @Test
    fun 쿠버네티스가_주는_시간은_모든_단계의_합보다_여유만큼_길다() {
        val pods = podSpecs()

        assertThat(pods.map { it.first }).containsExactlyInAnyOrderElementsOf(
            K8S_SERVICES.map { "k8s/services/$it.yml" } + K8S_SERVICES.map { "k8s-cd/base/$it/rollout.yaml" }
        )
        assertThat(pods).allSatisfy { (path, template) ->
            val spec = template.map("spec")
            assertThat(Duration.ofSeconds((spec["terminationGracePeriodSeconds"] as Int).toLong()))
                .describedAs(path)
                .isGreaterThanOrEqualTo(ShutdownBudget.TOTAL + MARGIN)
        }
    }

    @Test
    fun 종료_시간은_기본_파드_설정에만_있고_overlay가_바꾸지_않는다() {
        val setting = root.resolve("k8s-cd").walk().filter { it.isFile && POD_CLOSE_SETTING.containsMatchIn(it.readText()) }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .toList()

        assertThat(setting).containsExactlyInAnyOrderElementsOf(K8S_SERVICES.map { "k8s-cd/base/$it/rollout.yaml" })
    }

    @Test
    fun 쿠버네티스에서는_종료를_시작하기_전에_정한_시간만큼_요청을_더_받는다() {
        assertThat(podSpecs()).allSatisfy { (path, template) ->
            val container = template.map("spec").maps("containers").single()
            assertThat(container.map("lifecycle").map("preStop").map("exec")["command"])
                .describedAs(path)
                .isEqualTo(listOf("sleep", ShutdownBudget.PRE_STOP.toSeconds().toString()))
        }
    }

    @Test
    fun 사이드카는_서비스의_연결이_남아_있는_동안_먼저_끝나지_않는다() {
        val injected = podSpecs().filter { (_, template) ->
            template.map("metadata").mapOrEmpty("annotations")["sidecar.istio.io/inject"] == "true"
        }

        assertThat(injected).hasSameSizeAs(K8S_SERVICES).allSatisfy { (path, template) ->
            val proxy = Yaml().load<Map<String, Any>>(
                template.map("metadata").map("annotations")["proxy.istio.io/config"] as String
            )
            assertThat(proxy.map("proxyMetadata")["EXIT_ON_ZERO_ACTIVE_CONNECTIONS"]).describedAs(path).isEqualTo("true")
        }
    }

    @Test
    fun 도커_컴포즈가_주는_시간은_모든_단계의_합보다_여유만큼_길다() {
        val services = load(root.resolve("docker-compose.yml")).single().map("services")
        val built = services.keys.filter { services.map(it).containsKey("build") }

        assertThat(built).containsExactlyInAnyOrderElementsOf(K8S_SERVICES + "consistency-monitor")
        assertThat(built).allSatisfy { service ->
            assertThat(DurationStyle.detectAndParse(services.map(service)["stop_grace_period"].toString()))
                .describedAs(service)
                .isGreaterThanOrEqualTo(ShutdownBudget.TOTAL + MARGIN)
        }
    }

    @Test
    fun 공통_설정을_쓰지_않는_두_모듈만_단계의_시간을_설정_파일에_적고_웹_요청의_시간과_같다() {
        val settings = modules.flatMap { module ->
            module.resolve("src/main/resources").walk()
                .filter { it.extension in setOf("yml", "yaml", "properties") }
                .flatMap { file -> file.readLines().filter { SHUTDOWN_KEY.containsMatchIn(it) }.map { module.name to it.trim() } }
        }

        assertThat(settings.map { it.first }).containsExactlyInAnyOrder("api-gateway", "consistency-monitor")
        assertThat(settings.map { DurationStyle.detectAndParse(it.second.substringAfterLast(':').substringAfterLast('=').trim()) })
            .containsOnly(ShutdownBudget.WEB_REQUESTS)
    }

    @Test
    fun 두_서버는_부른_쪽이_기다리는_가장_긴_시간만큼은_도는_요청을_기다린다() {
        val sources = modules.flatMap { it.resolve("src/main/kotlin").walk().filter { file -> file.extension == "kt" } }
            .map { it.readText() }
        val grpcDeadlines = sources.flatMap { source ->
            GRPC_DEADLINE_SECONDS.findAll(source).map { Duration.ofSeconds(it.groupValues[1].toLong()) } +
                GRPC_DEADLINE_MILLIS.findAll(source).map { Duration.ofMillis(it.groupValues[1].toLong()) }
        }
        val gatewayTimeouts = root.resolve("api-gateway/src/main/resources").walk().filter { it.extension == "yml" }
            .flatMap { file -> GATEWAY_TIMEOUT.findAll(file.readText()).map { DurationStyle.detectAndParse(it.groupValues[1]) } }
            .toList()

        assertThat(grpcDeadlines).hasSizeGreaterThan(5).allSatisfy {
            assertThat(it).isLessThanOrEqualTo(ShutdownBudget.GRPC_CALLS)
        }
        assertThat(gatewayTimeouts).hasSize(3).allSatisfy {
            assertThat(it).isLessThanOrEqualTo(ShutdownBudget.WEB_REQUESTS)
        }
    }

    @Test
    fun 줄일_수_없는_라이브러리의_대기_시간은_정한_시간보다_길지_않다() {
        val webServerStop = Duration.ofMillis(NioEndpoint().executorTerminationTimeoutMillis + StandardContext().unloadDelay)

        assertThat(webServerStop).isEqualTo(ShutdownBudget.WEB_SERVER_STOP)
    }

    @Test
    fun 리스너와_작업은_느린_Kafka_발행_한_번이_끝날_만큼은_기다린다() {
        val sendTimeouts = listOf(
            "payment-service/src/main/kotlin/com/hoppingmall/payment/coupon/service/CouponCompensationPublisher.kt"
                to ShutdownBudget.KAFKA_LISTENERS,
            "hoppingmall-dlq/src/main/kotlin/com/hoppingmall/dlq/publisher/KafkaDLQMessagePublisher.kt"
                to ShutdownBudget.BACKGROUND_TASKS
        )

        assertThat(sendTimeouts).allSatisfy { (path, budget) ->
            val sendTimeout = SEND_TIMEOUT.findAll(root.resolve(path).readText()).single().groupValues[1].toLong()
            assertThat(budget).describedAs(path).isGreaterThanOrEqualTo(Duration.ofSeconds(sendTimeout))
        }
    }

    @Test
    fun 빈을_닫는_시간은_차례로_닫히는_프로듀서와_채널과_추적의_합이다() {
        val factoriesByModule = modules.associate { module ->
            module.name to module.resolve("src/main/kotlin").walk().filter { it.extension == "kt" }
                .sumOf { PRODUCER_FACTORY.findAll(it.readText()).count() }
        }
        val dlqRetry = 1

        assertThat(factoriesByModule).containsEntry("payment-service", 2)
        assertThat(factoriesByModule.values.max() + dlqRetry).isEqualTo(ShutdownBudget.BUSY_PRODUCERS)
        assertThat(ShutdownBudget.BEAN_CLOSE).isEqualTo(
            ShutdownBudget.PRODUCER_CLOSE.multipliedBy(ShutdownBudget.BUSY_PRODUCERS.toLong()) +
                ShutdownBudget.GRPC_CHANNELS + ShutdownBudget.TRACE_FLUSH
        )
    }

    @Test
    fun 공통_모듈을_쓰는_모든_서비스는_종료_설정을_스캔한다() {
        val applications = modules.flatMap { it.resolve("src/main/kotlin").walk().filter { file -> file.name.endsWith("Application.kt") } }
            .filter { it.readText().contains("@SpringBootApplication") }

        assertThat(applications).hasSize(K8S_SERVICES.size + 1)
        assertThat(applications.filterNot { it.readText().contains("\"com.hoppingmall.common\"") }.map { it.name })
            .containsExactlyInAnyOrder("ApiGatewayApplication.kt", "ConsistencyMonitorApplication.kt")
    }

    private fun podSpecs(): List<Pair<String, Map<String, Any>>> =
        listOf("k8s", "k8s-cd").flatMap { directory ->
            root.resolve(directory).walk().filter { it.extension in setOf("yml", "yaml") }
                .flatMap { file -> load(file).map { file.relativeTo(root).invariantSeparatorsPath to it } }
                .filter { (path, document) ->
                    document["kind"] in setOf("Deployment", "Rollout") && !path.startsWith("k8s/infra/")
                }
                .map { (path, document) -> path to document.map("spec").map("template") }
        }

    private fun load(file: File): List<Map<String, Any>> =
        file.reader().use { reader -> Yaml().loadAll(reader).filterIsInstance<Map<String, Any>>() }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any>.map(key: String): Map<String, Any> = getValue(key) as Map<String, Any>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any>.mapOrEmpty(key: String): Map<String, Any> = this[key] as? Map<String, Any> ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any>.maps(key: String): List<Map<String, Any>> = getValue(key) as List<Map<String, Any>>

    private companion object {
        val MARGIN: Duration = Duration.ofSeconds(5)
        val POD_CLOSE_SETTING = Regex("terminationGracePeriodSeconds|preStop")
        val SEND_TIMEOUT = Regex("""SEND_TIMEOUT_SECONDS = (\d+)L""")
        val PRODUCER_FACTORY = Regex("""\bDefaultKafkaProducerFactory(<[^>]*>)?\(""")
        val GRPC_DEADLINE_SECONDS = Regex("""DEADLINE_SECONDS = (\d+)L""")
        val GRPC_DEADLINE_MILLIS = Regex("""withDeadlineAfter\((\d+), TimeUnit.MILLISECONDS\)""")
        val GATEWAY_TIMEOUT = Regex("""response-timeout: (\d+\w+)""")
        val SHUTDOWN_KEY = Regex("timeout-per-shutdown-phase|shutdown-grace-period")
        val K8S_SERVICES = listOf(
            "api-gateway", "notification-service", "order-service", "payment-service",
            "product-service", "settlement-service", "user-service"
        )
    }
}
