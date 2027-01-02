package com.hoppingmall.common.grpc

import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.interceptor.GlobalServerInterceptorRegistry
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean

@DisplayName("gRPC 서버의 예외 대응 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerExceptionMappingConfigTest {

    private val scanRunner = ApplicationContextRunner().withUserConfiguration(CommonGrpcScanConfig::class.java)

    @ParameterizedTest
    @ValueSource(strings = ["net.devh.boot.grpc.server", "net.devh,io.grpc"])
    fun gRPC_서버_라이브러리가_없는_서비스는_그대로_뜨고_인터셉터가_없다(missingPackages: String) {
        scanRunner.withClassLoader(FilteredClassLoader(*missingPackages.split(",").toTypedArray())).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(GrpcServerExceptionMappingConfig::class.java)
            assertThat(context).doesNotHaveBean(BEAN)
        }
    }

    @Test
    fun 예외_로그와_요청_문맥보다_안쪽이고_순서를_정하지_않은_인터셉터보다_바깥이다() {
        ApplicationContextRunner()
            .withUserConfiguration(UnorderedInterceptorConfig::class.java, CommonGrpcScanConfig::class.java)
            .withConfiguration(AutoConfigurations.of(GrpcServerAutoConfiguration::class.java))
            .run { context ->
                assertThat(context).hasNotFailed()
                val interceptors = context.getBean(GlobalServerInterceptorRegistry::class.java).serverInterceptors

                assertThat(interceptors.map { it.javaClass.simpleName }).containsSubsequence(
                    "GrpcServerErrorLogInterceptor",
                    "GrpcRequestContextServerInterceptor",
                    "GrpcServerExceptionMappingInterceptor",
                    "UnorderedInterceptor"
                )
            }
    }

    class UnorderedInterceptor : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> = next.startCall(call, headers)
    }

    class UnorderedInterceptorConfig {

        @Bean
        @GrpcGlobalServerInterceptor
        fun unorderedInterceptor(): ServerInterceptor = UnorderedInterceptor()
    }

    private companion object {
        const val BEAN = "grpcServerExceptionMappingInterceptor"
    }
}
