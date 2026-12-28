package com.hoppingmall.common.grpc

import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse
import io.grpc.health.v1.HealthGrpc
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.stub.StreamObserver
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.config.GrpcServerProperties
import net.devh.boot.grpc.server.serverfactory.GrpcServerFactory
import net.devh.boot.grpc.server.service.GrpcService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.util.ClassUtils
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@DisplayName("gRPC 서버가 허용하는 keepalive 신호 간격")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerKeepAliveConfigTest {

    private val scanRunner = ApplicationContextRunner().withUserConfiguration(CommonGrpcScanConfig::class.java)

    private val configuredServer = withNettyServer(
        ApplicationContextRunner().withUserConfiguration(WaitingCallConfig::class.java, CommonGrpcScanConfig::class.java)
    )

    private val libraryDefaultServer = withNettyServer(
        ApplicationContextRunner().withUserConfiguration(WaitingCallConfig::class.java)
    )

    @Test
    fun gRPC_라이브러리가_없는_서비스는_그대로_뜨고_서버_설정이_없다() {
        assertNoServerSettingWithout("net.devh", "io.grpc")
    }

    @Test
    fun gRPC_클라이언트만_있는_서비스는_그대로_뜨고_서버_설정이_없다() {
        assertThat(ClassUtils.isPresent("io.grpc.ManagedChannel", FilteredClassLoader(SERVER_LIBRARY))).isTrue()

        assertNoServerSettingWithout(SERVER_LIBRARY)
    }

    @Test
    fun 서버는_5초_간격까지_허용하고_호출이_없을_때의_신호도_허용한다() {
        configuredServer.run { context ->
            assertThat(context).hasNotFailed()
            val transport = transportOf(context.getBean(GrpcServerFactory::class.java).createServer())

            assertThat(ReflectionTestUtils.getField(transport, "permitKeepAliveTimeInNanos"))
                .isEqualTo(TimeUnit.SECONDS.toNanos(5))
            assertThat(ReflectionTestUtils.getField(transport, "permitKeepAliveWithoutCalls")).isEqualTo(true)
        }
    }

    @Test
    fun 클라이언트가_보내는_간격은_서버가_허용하는_간격의_두_배_이상이다() {
        assertThat(GrpcKeepAlive.CLIENT_PING_INTERVAL)
            .isGreaterThanOrEqualTo(GrpcKeepAlive.SERVER_MIN_PING_INTERVAL.multipliedBy(2))
    }

    @Test
    fun 클라이언트_간격으로_신호를_보내도_끊지_않고_라이브러리_기본값의_서버는_끊는다() {
        configuredServer.run { configured ->
            assertThat(configured).hasNotFailed()
            libraryDefaultServer.run { libraryDefault ->
                assertThat(libraryDefault).hasNotFailed()
                PingingClients(configured).use { permitted ->
                    PingingClients(libraryDefault).use { refused ->
                        val failure = catchThrowableOfType(ExecutionException::class.java) {
                            refused.waitingCall.get(CUT_OFF_LIMIT.seconds, TimeUnit.SECONDS)
                        }
                        assertThat(Status.fromThrowable(failure).description).contains("too_many_pings")
                        assertThat(refused.idleConnectionLostWithin(GrpcKeepAlive.CLIENT_PING_INTERVAL)).isTrue()

                        assertThat(permitted.idleConnectionLostWithin(Duration.ofSeconds(3))).isFalse()
                        assertThat(permitted.waitingCall.isDone).isFalse()
                        permitted.answerWaitingCall()
                        assertThat(permitted.waitingCall.get(5, TimeUnit.SECONDS).status)
                            .isEqualTo(HealthCheckResponse.ServingStatus.SERVING)
                    }
                }
            }
        }
    }

    private fun assertNoServerSettingWithout(vararg packages: String) {
        scanRunner.withClassLoader(FilteredClassLoader(*packages)).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(GrpcServerKeepAliveConfig::class.java)
            assertThat(context).doesNotHaveBean("grpcServerKeepAliveConfigurer")
        }
    }

    private fun withNettyServer(runner: ApplicationContextRunner) = runner
        .withConfiguration(
            AutoConfigurations.of(GrpcServerAutoConfiguration::class.java, GrpcServerFactoryAutoConfiguration::class.java)
        )
        .withPropertyValues("grpc.server.address=127.0.0.1", "grpc.server.port=0")

    private fun transportOf(server: Server): Any =
        checkNotNull(ReflectionTestUtils.getField(server, "transportServer"))

    class WaitingCallService : HealthGrpc.HealthImplBase() {
        val waiting = LinkedBlockingQueue<StreamObserver<HealthCheckResponse>>()

        override fun check(request: HealthCheckRequest, observer: StreamObserver<HealthCheckResponse>) {
            waiting.add(observer)
        }
    }

    class WaitingCallConfig {

        @Bean
        @GrpcService
        fun waitingCallService() = WaitingCallService()
    }

    private class PingingClients(context: ApplicationContext) : AutoCloseable {
        private val port = context.getBean(GrpcServerProperties::class.java).port
        private val service = context.getBean(WaitingCallService::class.java)
        private val callingChannel = channel(pingWithoutCalls = false)
        private val idleChannel = channel(pingWithoutCalls = true).also { awaitReady(it) }
        val waitingCall: Future<HealthCheckResponse> =
            HealthGrpc.newFutureStub(callingChannel).check(HealthCheckRequest.getDefaultInstance())

        fun answerWaitingCall() {
            val observer = checkNotNull(service.waiting.poll(5, TimeUnit.SECONDS))
            observer.onNext(
                HealthCheckResponse.newBuilder().setStatus(HealthCheckResponse.ServingStatus.SERVING).build()
            )
            observer.onCompleted()
        }

        fun idleConnectionLostWithin(limit: Duration): Boolean {
            val deadline = System.nanoTime() + limit.toNanos()
            while (System.nanoTime() < deadline) {
                if (idleChannel.getState(false) != ConnectivityState.READY) return true
                Thread.sleep(50)
            }
            return false
        }

        private fun awaitReady(channel: ManagedChannel) {
            repeat(200) {
                if (channel.getState(true) == ConnectivityState.READY) return
                Thread.sleep(50)
            }
            error("연결되지 않았습니다")
        }

        private fun channel(pingWithoutCalls: Boolean): ManagedChannel =
            NettyChannelBuilder.forAddress("127.0.0.1", port)
                .usePlaintext()
                .intercept(InternalTokenClientInterceptor(COMMON_SCAN_TOKEN))
                .keepAliveTime(GrpcKeepAlive.CLIENT_PING_INTERVAL.seconds, TimeUnit.SECONDS)
                .keepAliveWithoutCalls(pingWithoutCalls)
                .build()

        override fun close() {
            listOf(callingChannel, idleChannel).forEach { it.shutdownNow() }
        }
    }

    private companion object {
        const val SERVER_LIBRARY = "net.devh.boot.grpc.server"
        val CUT_OFF_LIMIT: Duration = Duration.ofSeconds(60)
    }
}
