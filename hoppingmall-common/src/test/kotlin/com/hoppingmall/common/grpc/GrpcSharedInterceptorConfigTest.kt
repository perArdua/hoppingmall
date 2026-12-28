package com.hoppingmall.common.grpc

import io.opentelemetry.api.OpenTelemetry
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorRegistry
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Import

@DisplayName("내부 토큰, 기본 기한, 추적 인터셉터의 공통 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcSharedInterceptorConfigTest {

    private val scanRunner = ApplicationContextRunner()
        .withUserConfiguration(CommonGrpcScanConfig::class.java)
        .withBean(OpenTelemetry::class.java, { OpenTelemetry.noop() })

    private val tracedRunner = scanRunner.withPropertyValues("management.tracing.enabled=true")

    @Test
    fun gRPC_라이브러리가_없는_서비스는_그대로_뜨고_인터셉터가_없다() {
        assertRegisteredWithout("net.devh", "io.grpc", "io.opentelemetry.instrumentation.grpc", "io.github.resilience4j")
    }

    @Test
    fun gRPC_클라이언트만_있는_서비스는_보내는_쪽만_등록한다() {
        assertRegisteredWithout("net.devh.boot.grpc.server", expected = CLIENT)
    }

    @Test
    fun gRPC_서버만_있는_서비스는_받는_쪽만_등록한다() {
        assertRegisteredWithout("net.devh.boot.grpc.client", expected = SERVER)
    }

    @Test
    fun 둘_다_있는_서비스는_둘_다_등록하고_재시도와_재연결_대기_초기화는_등록하지_않는다() {
        assertRegisteredWithout(expected = CLIENT + SERVER)
        tracedRunner.run { context ->
            assertThat(context).doesNotHaveBean("grpcRetry")
            assertThat(context).doesNotHaveBean(ConnectBackoffResetClientInterceptor::class.java)
        }
    }

    @Test
    fun 추적을_끄면_추적만_빠진다() {
        scanRunner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.beanDefinitionNames.filter { it in CLIENT + SERVER })
                .containsExactlyInAnyOrder("deadlineClientInterceptor", "internalTokenClientInterceptor", "internalTokenServerInterceptor")
        }
    }

    @Test
    fun 보내는_쪽_추적을_직접_들여온_서비스는_추적을_켜도_꺼도_한_번만_거친다() {
        listOf(scanRunner, tracedRunner).forEach { runner ->
            withGrpc(runner.withUserConfiguration(ImportingClientTelemetry::class.java)).run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors.map { it.javaClass.simpleName })
                    .containsExactly(
                        "TracingClientInterceptor",
                        "GrpcRequestContextClientInterceptor",
                        "DeadlineClientInterceptor",
                        "InternalTokenClientInterceptor"
                    )
            }
        }
    }

    @Test
    fun 받는_쪽은_내부_토큰을_추적과_요청_문맥보다_먼저_확인한다() {
        withGrpc(tracedRunner).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors.map { it.javaClass.simpleName })
                .containsSubsequence(
                    "GrpcServerErrorLogInterceptor",
                    "InternalTokenServerInterceptor",
                    "TracingServerInterceptor",
                    "GrpcRequestContextServerInterceptor"
                )
        }
    }

    private fun withGrpc(runner: ApplicationContextRunner) = runner.withConfiguration(
        AutoConfigurations.of(GrpcServerAutoConfiguration::class.java, GrpcClientAutoConfiguration::class.java)
    )

    private fun assertRegisteredWithout(vararg packages: String, expected: Set<String> = emptySet()) {
        tracedRunner.withClassLoader(FilteredClassLoader(*packages)).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.beanDefinitionNames.filter { it in CLIENT + SERVER }).containsExactlyInAnyOrderElementsOf(expected)
        }
    }

    @Import(GrpcClientTelemetry::class)
    class ImportingClientTelemetry

    private companion object {
        val CLIENT = setOf("deadlineClientInterceptor", "internalTokenClientInterceptor", "otelGrpcClientInterceptor")
        val SERVER = setOf("internalTokenServerInterceptor", "otelGrpcServerInterceptor")
    }
}
