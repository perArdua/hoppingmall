package com.hoppingmall.common.grpc

import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse
import io.grpc.health.v1.HealthGrpc
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("서버가 받은 gRPC 호출을 채널이 스스로 다시 보내지 않는다")
@DisplayNameGeneration(ReplaceUnderscores::class)
@Tag("every-module")
class GrpcClientNoRetryPolicyTest {

    private val service = FailingHealthService()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        .addService(service)
        .build()
        .start()

    private val modules = checkNotNull(File("..").listFiles()).filter { it.resolve("src/main").isDirectory }

    @AfterEach
    fun stop() {
        server.shutdownNow()
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["UNAVAILABLE", "RESOURCE_EXHAUSTED", "ABORTED", "INTERNAL", "UNKNOWN"])
    fun 공통_설정의_채널은_서버가_오류로_답한_호출을_한_번만_보낸다(code: Status.Code) {
        service.answer = Status.fromCode(code)

        ApplicationContextRunner()
            .withUserConfiguration(CommonGrpcScanConfig::class.java)
            .withConfiguration(AutoConfigurations.of(GrpcClientAutoConfiguration::class.java))
            .withPropertyValues(
                "grpc.client.$PEER.address=static://127.0.0.1:${server.port}",
                "grpc.client.$PEER.negotiation-type=plaintext"
            )
            .run { context ->
                val stub = HealthGrpc.newBlockingStub(context.getBean(GrpcChannelFactory::class.java).createChannel(PEER))

                val thrown = catchThrowableOfType(StatusRuntimeException::class.java) {
                    stub.withDeadlineAfter(10, TimeUnit.SECONDS).check(HealthCheckRequest.getDefaultInstance())
                }

                assertThat(thrown.status.code).isEqualTo(code)
                assertThat(service.received.get()).isEqualTo(1)
            }
    }

    @Test
    fun 어느_모듈의_main_코드와_설정에도_채널의_재시도나_헤징_정책이_없다() {
        val files = modules.flatMap { module ->
            module.resolve("src/main").walk().filter { it.extension in setOf("kt", "java", "yml", "yaml", "properties", "json") }
        }

        assertThat(files.map { it.name }).contains("GrpcClientKeepAliveConfig.kt", "application.yml", "application-k8s.yml")
        assertThat(files.filter { CHANNEL_RETRY.containsMatchIn(it.readText()) }.map { it.path }).isEmpty()
    }

    class FailingHealthService : HealthGrpc.HealthImplBase() {
        val received = AtomicInteger()

        @Volatile
        var answer: Status = Status.UNAVAILABLE

        override fun check(request: HealthCheckRequest, observer: StreamObserver<HealthCheckResponse>) {
            received.incrementAndGet()
            observer.onError(answer.asRuntimeException())
        }
    }

    private companion object {
        const val PEER = "peer"
        val CHANNEL_RETRY = Regex(
            "enableRetry|retry-?policy|hedging|service-?config|maxRetryAttempts|maxHedgedAttempts",
            RegexOption.IGNORE_CASE
        )
    }
}
