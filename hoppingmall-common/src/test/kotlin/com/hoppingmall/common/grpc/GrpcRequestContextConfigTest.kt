package com.hoppingmall.common.grpc

import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.interceptor.GlobalClientInterceptorRegistry
import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean

@DisplayName("gRPC 요청 문맥 인터셉터 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcRequestContextConfigTest {

    private val scanRunner = ApplicationContextRunner().withUserConfiguration(CommonGrpcScanConfig::class.java)

    @Test
    fun gRPC_라이브러리가_없는_서비스는_그대로_뜨고_인터셉터가_없다() {
        assertRegisteredWithout("net.devh", "io.grpc", "kotlinx.coroutines")
    }

    @Test
    fun gRPC_클라이언트만_있는_서비스는_보내는_쪽만_등록한다() {
        assertRegisteredWithout("net.devh.boot.grpc.server", expected = arrayOf(CLIENT))
    }

    @Test
    fun gRPC_서버만_있는_서비스는_받는_쪽만_등록한다() {
        assertRegisteredWithout("net.devh.boot.grpc.client", expected = arrayOf(SERVER))
    }

    @Test
    fun 둘_다_있는_서비스는_둘_다_한_번씩_등록한다() {
        assertRegisteredWithout(expected = arrayOf(CLIENT, SERVER))
    }

    @Test
    fun 순서를_정하지_않은_인터셉터가_먼저_등록돼도_요청_문맥이_그보다_바깥이다() {
        ApplicationContextRunner()
            .withUserConfiguration(UnorderedInterceptorConfig::class.java, CommonGrpcScanConfig::class.java)
            .withConfiguration(
                AutoConfigurations.of(GrpcServerAutoConfiguration::class.java, GrpcClientAutoConfiguration::class.java)
            )
            .run { context ->
                assertThat(context).hasNotFailed()
                val server = context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors
                val client = context.getBean(GlobalClientInterceptorRegistry::class.java).clientInterceptors

                assertThat(server.map { it.javaClass.simpleName }).containsSubsequence(
                    "GrpcRequestContextServerInterceptor", "UnorderedServerInterceptor"
                )
                assertThat(client.map { it.javaClass.simpleName }).containsSubsequence(
                    "GrpcRequestContextClientInterceptor", "UnorderedClientInterceptor"
                )
            }
    }

    private fun assertRegisteredWithout(vararg packages: String, expected: Array<String> = emptyArray()) {
        scanRunner.withClassLoader(FilteredClassLoader(*packages)).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.beanDefinitionNames.filter { it in setOf(CLIENT, SERVER) })
                .containsExactlyInAnyOrder(*expected)
        }
    }

    class UnorderedServerInterceptor : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> = next.startCall(call, headers)
    }

    class UnorderedClientInterceptor : ClientInterceptor {
        override fun <ReqT, RespT> interceptCall(
            method: MethodDescriptor<ReqT, RespT>,
            callOptions: CallOptions,
            next: Channel
        ): ClientCall<ReqT, RespT> = next.newCall(method, callOptions)
    }

    class UnorderedInterceptorConfig {

        @Bean
        @GrpcGlobalServerInterceptor
        fun unorderedServerInterceptor(): ServerInterceptor = UnorderedServerInterceptor()

        @Bean
        @GrpcGlobalClientInterceptor
        fun unorderedClientInterceptor(): ClientInterceptor = UnorderedClientInterceptor()
    }

    private companion object {
        const val CLIENT = "grpcRequestContextClientInterceptor"
        const val SERVER = "grpcRequestContextServerInterceptor"
    }
}
