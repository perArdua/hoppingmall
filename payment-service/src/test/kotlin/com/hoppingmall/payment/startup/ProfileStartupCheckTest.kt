package com.hoppingmall.payment.startup

import com.github.dockerjava.api.model.ExposedPort
import com.github.dockerjava.api.model.PortBinding
import com.github.dockerjava.api.model.Ports
import com.hoppingmall.common.startup.RequiredProfileCheck
import com.hoppingmall.dlq.metrics.DLQMetrics
import com.hoppingmall.dlq.metrics.DefaultDLQMetrics
import com.hoppingmall.idempotency.IdempotencyAspect
import com.hoppingmall.payment.PaymentServiceApplication
import com.hoppingmall.payment.coupon.infrastructure.CouponStockReconciliationScheduler
import io.github.resilience4j.retry.Retry
import io.github.resilience4j.retry.RetryRegistry
import io.grpc.Status
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorRegistry
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

@Tag("startup")
@DisplayName("운영 프로필 설정으로 애플리케이션 기동")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ProfileStartupCheckTest {

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 운영_프로필_설정과_필수_환경_변수만으로_컨텍스트가_뜬다(profile: String) {
        SpringApplicationBuilder(PaymentServiceApplication::class.java)
            .environment(requiredEnvironment())
            .profiles(profile)
            .initializers(RequiredProfileCheck())
            .run(*infrastructureArguments())
            .use { context ->
                assertThat(context.isActive).isTrue()
                assertHttpRequestIsMeasured(context, profile)
                assertThat(context.getBean(PrometheusMeterRegistry::class.java).scrape())
                    .describedAs("%s 프로필의 스크레이프에 있는 DB 연결 풀과 gRPC 처리 풀 지표", profile)
                    .contains(
                        "hikaricp_connections_active{",
                        "hikaricp_connections_pending{",
                        "hikaricp_connections_max{",
                        "hikaricp_connections_acquire_seconds_count{",
                        "executor_idle_seconds_count{"
                    )
                assertThat(context.getBeanNamesForType(IdempotencyAspect::class.java))
                    .describedAs("%s 프로필에 등록된 IdempotencyAspect 빈", profile)
                    .containsExactly("idempotencyAspect")
                assertThat(context.getBeansOfType(DLQMetrics::class.java).values)
                    .describedAs("%s 프로필에 등록된 DLQMetrics 빈", profile)
                    .singleElement()
                    .isInstanceOf(DefaultDLQMetrics::class.java)
                assertThat(context.getBeanNamesForType(CouponStockReconciliationScheduler::class.java))
                    .describedAs("%s 프로필에 등록된 CouponStockReconciliationScheduler 빈", profile)
                    .containsExactly("couponStockReconciliationScheduler")
                assertThat(context.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors.map { it.javaClass.simpleName })
                    .describedAs("%s 프로필에서 보내는 gRPC 호출이 거치는 순서", profile)
                    .containsExactly(
                        "MetricCollectingClientInterceptor",
                        "MetricsClientInterceptor",
                        "ObservationGrpcClientInterceptor",
                        "TracingClientInterceptor",
                        "GrpcRequestContextClientInterceptor",
                        "DeadlineClientInterceptor",
                        "InternalTokenClientInterceptor"
                    )
                assertThat(context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.map { it.javaClass.simpleName })
                    .describedAs("%s 프로필에서 받는 gRPC 호출이 거치는 순서", profile)
                    .containsExactly(
                        "GrpcServerErrorLogInterceptor",
                        "GrpcRequestScope",
                        "MetricCollectingServerInterceptor",
                        "ObservationGrpcServerInterceptor",
                        "InternalTokenServerInterceptor",
                        "TracingServerInterceptor",
                        "GrpcRequestContextServerInterceptor",
                        "GrpcServerExceptionMappingInterceptor",
                        "GrpcHandlerPoolServerInterceptor"
                    )
                val retry = context.getBean("grpcRetry", Retry::class.java)
                assertThat(context.getBean(RetryRegistry::class.java).retry("grpc")).isSameAs(retry)
                assertThat(listOf(Status.UNAVAILABLE, Status.INVALID_ARGUMENT).map { retry.retryConfig.exceptionPredicate.test(it.asRuntimeException()) })
                    .describedAs("%s 프로필에서 gRPC 조회가 UNAVAILABLE과 INVALID_ARGUMENT를 다시 시도하는지", profile)
                    .containsExactly(true, false)
            }
    }

    private fun assertHttpRequestIsMeasured(context: ConfigurableApplicationContext, profile: String) {
        val port = (context as ServletWebServerApplicationContext).webServer.port
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/startup-check")).build()
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding())

        await().untilAsserted {
            assertThat(context.getBean(PrometheusMeterRegistry::class.java).scrape().lines().filter { it.startsWith("http_server_requests_seconds_bucket{") })
                .describedAs("%s 프로필에서 경보가 읽는 HTTP 지연 구간", profile)
                .anySatisfy { assertThat(it).contains("le=\"3.0\"") }
                .anySatisfy { assertThat(it).contains("le=\"5.0\"") }
        }
    }

    private fun requiredEnvironment(): StandardEnvironment = StandardEnvironment().apply {
        propertySources.addFirst(
            SystemEnvironmentPropertySource(
                "startupCheckEnvironment",
                mapOf(
                    "MYSQL_ROOT_PASSWORD" to mysql.password,
                    "INTERNAL_SERVICE_TOKEN" to UUID.randomUUID().toString(),
                    "GATEWAY_IDENTITY_SECRET" to UUID.randomUUID().toString(),
                    "JWT_SECRET" to UUID.randomUUID().toString()
                )
            )
        )
    }

    private fun infrastructureArguments(): Array<String> = arrayOf(
        "--spring.datasource.url=${mysql.jdbcUrl}",
        "--spring.datasource.username=${mysql.username}",
        "--spring.data.redis.host=$LOOPBACK",
        "--spring.data.redis.port=$redisPort",
        "--spring.data.redis.cluster.nodes=$LOOPBACK:$redisPort",
        "--spring.data.redis.redisson.config=clusterServersConfig:\n  nodeAddresses:\n    - \"redis://$LOOPBACK:$redisPort\"",
        "--spring.kafka.bootstrap-servers=$UNREACHABLE_KAFKA",
        "--spring.kafka.consumer.bootstrap-servers=$UNREACHABLE_KAFKA",
        "--spring.kafka.producer.bootstrap-servers=$UNREACHABLE_KAFKA",
        "--server.port=0",
        "--grpc.server.port=0"
    )

    companion object {
        private const val LOOPBACK = "127.0.0.1"
        private const val CLUSTER_BUS_PORT = 16379
        private const val UNREACHABLE_KAFKA = "127.0.0.1:9"
        private val redisPort = ServerSocket(0).use { it.localPort }

        private val mysql = MySQLContainer("mysql:8.0.44").withDatabaseName("payment_db")
        private val redis = GenericContainer("redis:7.2-alpine")
            .withExposedPorts(redisPort)
            .withCreateContainerCmdModifier { command ->
                command.hostConfig?.withPortBindings(PortBinding(Ports.Binding.bindPort(redisPort), ExposedPort(redisPort)))
            }
            .withCommand(
                "redis-server", "--port", "$redisPort", "--cluster-enabled", "yes",
                "--cluster-port", "$CLUSTER_BUS_PORT",
                "--cluster-announce-ip", LOOPBACK, "--cluster-announce-port", "$redisPort"
            )
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))

        @JvmStatic
        @BeforeAll
        fun startInfrastructure() {
            mysql.start()
            redis.start()
            redis.execInContainer("redis-cli", "-p", "$redisPort", "cluster", "addslotsrange", "0", "16383")
            repeat(60) {
                if (redis.execInContainer("redis-cli", "-p", "$redisPort", "cluster", "info").stdout.contains("cluster_state:ok")) {
                    return
                }
                Thread.sleep(500)
            }
            error("Redis 클러스터가 준비되지 않았습니다")
        }

        @JvmStatic
        @AfterAll
        fun stopInfrastructure() {
            redis.stop()
            mysql.stop()
        }
    }
}
