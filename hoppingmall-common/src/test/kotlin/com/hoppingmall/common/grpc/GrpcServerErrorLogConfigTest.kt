package com.hoppingmall.common.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthGrpc
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.reflection.v1alpha.ServerReflectionGrpc
import io.grpc.reflection.v1alpha.ServerReflectionRequest
import io.grpc.reflection.v1alpha.ServerReflectionResponse
import io.grpc.stub.StreamObserver
import net.devh.boot.grpc.server.autoconfigure.GrpcHealthServiceAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcReflectionServiceAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.util.ClassUtils
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@DisplayName("gRPC 서버의 예상 못 한 예외 로그 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerErrorLogConfigTest {

    private val scanRunner = ApplicationContextRunner().withUserConfiguration(CommonGrpcScanConfig::class.java)

    private val serverRunner = withGrpcServer(scanRunner)

    private val failingFirstRunner = withGrpcServer(
        ApplicationContextRunner()
            .withUserConfiguration(FailingInterceptorConfig::class.java, CommonGrpcScanConfig::class.java)
    )

    @Test
    fun gRPC_라이브러리가_없는_서비스는_그대로_뜨고_인터셉터가_없다() {
        scanRunner
            .withClassLoader(FilteredClassLoader("net.devh", "io.grpc"))
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).doesNotHaveBean(GrpcServerErrorLogConfig::class.java)
                assertThat(context).doesNotHaveBean("grpcServerErrorLogInterceptor")
            }
    }

    @Test
    fun gRPC_클라이언트만_있는_서비스는_그대로_뜨고_인터셉터가_없다() {
        val clientOnly = FilteredClassLoader("net.devh.boot.grpc.server")
        assertThat(ClassUtils.isPresent("io.grpc.ManagedChannel", clientOnly)).isTrue()
        assertThat(ClassUtils.isPresent("io.grpc.ServerInterceptor", clientOnly)).isTrue()

        scanRunner
            .withClassLoader(clientOnly)
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).doesNotHaveBean(GrpcServerErrorLogConfig::class.java)
                assertThat(context).doesNotHaveBean("grpcServerErrorLogInterceptor")
            }
    }

    @Test
    fun 먼저_등록된_인터셉터가_있어도_가장_바깥에서_그_인터셉터가_낸_고장까지_남긴다() {
        failingFirstRunner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.first())
                .isInstanceOf(GrpcServerErrorLogInterceptor::class.java)

            val errors = errorsWhile { channel ->
                assertThat(healthStatusOf(channel, "")).isEqualTo(Status.Code.INTERNAL)
            }

            assertThat(errors.map { it.formattedMessage })
                .containsExactly("UnhandledException: method=grpc.health.v1.Health/Check, status=INTERNAL, message=인터셉터 고장")
        }
    }

    @Test
    fun 상태_검사와_리플렉션_호출은_남기지_않는다() {
        serverRunner.run { context ->
            assertThat(context).hasNotFailed()

            val errors = errorsWhile { channel ->
                assertThat(healthStatusOf(channel, "")).isEqualTo(Status.Code.OK)
                assertThat(healthStatusOf(channel, "없는 서비스")).isEqualTo(Status.Code.NOT_FOUND)
                assertThat(reflectedServices(channel)).contains("grpc.health.v1.Health")
            }

            assertThat(errors).isEmpty()
        }
    }

    private fun withGrpcServer(runner: ApplicationContextRunner) = runner
        .withConfiguration(
            AutoConfigurations.of(
                GrpcServerAutoConfiguration::class.java,
                GrpcServerFactoryAutoConfiguration::class.java,
                GrpcHealthServiceAutoConfiguration::class.java,
                GrpcReflectionServiceAutoConfiguration::class.java
            )
        )
        .withPropertyValues("grpc.server.port=-1", "grpc.server.in-process-name=$SERVER_NAME")

    private fun healthStatusOf(channel: ManagedChannel, service: String): Status.Code {
        val request = HealthCheckRequest.newBuilder().setService(service).build()
        val thrown = catchThrowableOfType(StatusRuntimeException::class.java) {
            HealthGrpc.newBlockingStub(channel).check(request)
        }
        return thrown?.status?.code ?: Status.Code.OK
    }

    private fun reflectedServices(channel: ManagedChannel): List<String> {
        val responses = LinkedBlockingQueue<ServerReflectionResponse>()
        val requests = ServerReflectionGrpc.newStub(channel).serverReflectionInfo(
            object : StreamObserver<ServerReflectionResponse> {
                override fun onNext(value: ServerReflectionResponse) {
                    responses.add(value)
                }

                override fun onError(t: Throwable) = Unit
                override fun onCompleted() = Unit
            }
        )
        requests.onNext(ServerReflectionRequest.newBuilder().setListServices("").build())
        val response = checkNotNull(responses.poll(10, TimeUnit.SECONDS))
        requests.onCompleted()
        return response.listServicesResponse.serviceList.map { it.name }
    }

    private fun errorsWhile(calls: (ManagedChannel) -> Unit): List<ILoggingEvent> {
        val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val channel = InProcessChannelBuilder.forName(SERVER_NAME)
            .intercept(InternalTokenClientInterceptor(COMMON_SCAN_TOKEN))
            .build()
        rootLogger.addAppender(appender)
        try {
            calls(channel)
        } finally {
            channel.shutdownNow()
            assertThat(channel.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
            rootLogger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.ERROR }
    }

    class FailingInterceptorConfig {

        @Bean
        @GrpcGlobalServerInterceptor
        fun failingInterceptor(): ServerInterceptor = object : ServerInterceptor {
            override fun <ReqT, RespT> interceptCall(
                call: ServerCall<ReqT, RespT>,
                headers: Metadata,
                next: ServerCallHandler<ReqT, RespT>
            ): ServerCall.Listener<ReqT> {
                call.close(Status.INTERNAL.withDescription("인터셉터 고장"), Metadata())
                return object : ServerCall.Listener<ReqT>() {}
            }
        }
    }

    private companion object {
        const val SERVER_NAME = "error-log-config-test"
    }
}
