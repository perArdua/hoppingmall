package com.hoppingmall.common.grpc

import io.grpc.Channel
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.test.util.ReflectionTestUtils
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.TimeUnit

@DisplayName("닫지 않고 사라진 gRPC 상대를 알아채는 클라이언트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcClientKeepAliveConfigTest {

    private val scanRunner = ApplicationContextRunner().withUserConfiguration(CommonGrpcScanConfig::class.java)

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        .addService(AnsweringHealthService())
        .permitKeepAliveTime(GrpcKeepAlive.SERVER_MIN_PING_INTERVAL.seconds, TimeUnit.SECONDS)
        .permitKeepAliveWithoutCalls(true)
        .build()
        .start()

    private val relay = VanishingPeerRelay(server.port)
    private val libraryDefaultRelay = VanishingPeerRelay(server.port)

    @AfterEach
    fun stop() {
        relay.close()
        libraryDefaultRelay.close()
        server.shutdownNow()
    }

    @Test
    fun gRPC_라이브러리가_없는_서비스는_그대로_뜨고_클라이언트_설정이_없다() {
        assertNoClientSettingWithout("net.devh", "io.grpc")
    }

    @Test
    fun gRPC_서버만_있는_서비스는_그대로_뜨고_클라이언트_설정이_없다() {
        assertNoClientSettingWithout("net.devh.boot.grpc.client")
    }

    @Test
    fun 채널은_호출이_있을_때_10초마다_확인하고_5초를_기다린다() {
        withChannels(scanRunner, relay).run { context ->
            assertThat(context).hasNotFailed()
            val transportFactory = transportFactoryOf(context)

            assertThat(ReflectionTestUtils.getField(transportFactory, "keepAliveTimeNanos"))
                .isEqualTo(TimeUnit.SECONDS.toNanos(10))
            assertThat(ReflectionTestUtils.getField(transportFactory, "keepAliveTimeoutNanos"))
                .isEqualTo(TimeUnit.SECONDS.toNanos(5))
            assertThat(ReflectionTestUtils.getField(transportFactory, "keepAliveWithoutCalls")).isEqualTo(false)
        }
    }

    @Test
    fun 상대가_닫지_않고_사라져_다른_곳에_뜨면_새로_연결하고_라이브러리_기본값의_채널은_옛_연결에_머문다() {
        withChannels(scanRunner, relay).run { configured ->
            assertThat(configured).hasNotFailed()
            withChannels(ApplicationContextRunner(), libraryDefaultRelay).run { libraryDefault ->
                assertThat(libraryDefault).hasNotFailed()
                val channel = channelOf(configured)
                val libraryDefaultChannel = channelOf(libraryDefault)
                assertThat(statusOf(channel, FIRST_CALL_LIMIT)).isEqualTo(Status.Code.OK)
                assertThat(statusOf(libraryDefaultChannel, FIRST_CALL_LIMIT)).isEqualTo(Status.Code.OK)

                relay.stopForwardingOpenConnections()
                libraryDefaultRelay.stopForwardingOpenConnections()

                assertThat(statusOf(channel)).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
                assertThat(answeredWithin(RECOVERY_LIMIT, channel)).isTrue()
                assertThat(relay.acceptedConnections).isEqualTo(2)

                assertThat(answeredWithin(Duration.ofSeconds(3), libraryDefaultChannel)).isFalse()
                assertThat(libraryDefaultRelay.acceptedConnections).isEqualTo(1)
            }
        }
    }

    private fun assertNoClientSettingWithout(vararg packages: String) {
        scanRunner.withClassLoader(FilteredClassLoader(*packages)).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(GrpcClientKeepAliveConfig::class.java)
            assertThat(context).doesNotHaveBean("grpcClientKeepAliveConfigurer")
        }
    }

    private fun withChannels(runner: ApplicationContextRunner, relay: VanishingPeerRelay) = runner
        .withConfiguration(AutoConfigurations.of(GrpcClientAutoConfiguration::class.java))
        .withPropertyValues(
            "grpc.client.$PEER.address=static://127.0.0.1:${relay.port}",
            "grpc.client.$PEER.negotiation-type=plaintext"
        )

    private fun channelOf(context: ApplicationContext): Channel =
        context.getBean(GrpcChannelFactory::class.java).createChannel(PEER)

    private fun transportFactoryOf(context: ApplicationContext): Any {
        channelOf(context)
        val factory = context.getBean(GrpcChannelFactory::class.java)
        val nettyFactory = checkNotNull(ReflectionTestUtils.getField(factory, "alternativeChannelFactory"))
        val channels = ReflectionTestUtils.getField(nettyFactory, "channels") as Map<*, *>
        val channelImpl = checkNotNull(ReflectionTestUtils.getField(checkNotNull(channels[PEER]), "delegate"))
        return checkNotNull(ReflectionTestUtils.getField(channelImpl, "originalTransportFactory"))
    }

    private fun answeredWithin(limit: Duration, channel: Channel): Boolean {
        val end = System.nanoTime() + limit.toNanos()
        while (System.nanoTime() < end) {
            if (statusOf(channel) == Status.Code.OK) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun statusOf(channel: Channel, limit: Duration = Duration.ofSeconds(1)): Status.Code = try {
        HealthGrpc.newBlockingStub(channel)
            .withDeadlineAfter(limit.toMillis(), TimeUnit.MILLISECONDS)
            .check(HealthCheckRequest.getDefaultInstance())
        Status.Code.OK
    } catch (e: StatusRuntimeException) {
        e.status.code
    }

    class AnsweringHealthService : HealthGrpc.HealthImplBase() {
        override fun check(request: HealthCheckRequest, observer: StreamObserver<HealthCheckResponse>) {
            observer.onNext(
                HealthCheckResponse.newBuilder().setStatus(HealthCheckResponse.ServingStatus.SERVING).build()
            )
            observer.onCompleted()
        }
    }

    private companion object {
        const val PEER = "peer"
        val FIRST_CALL_LIMIT: Duration = Duration.ofSeconds(10)
        val RECOVERY_LIMIT: Duration = Duration.ofSeconds(30)
    }
}
