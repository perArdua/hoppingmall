package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcKeepAlive
import com.hoppingmall.payment.PaymentServiceApplication
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.serverfactory.GrpcServerFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.test.util.ReflectionTestUtils
import java.io.File

@DisplayName("payment-service gRPC 서버의 keepalive 허용")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerKeepAliveRegistrationTest {

    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(GrpcServerAutoConfiguration::class.java, GrpcServerFactoryAutoConfiguration::class.java)
        )
        .withPropertyValues("grpc.server.address=127.0.0.1", "grpc.server.port=0")
        .withPropertyValues("internal.service.token=test-internal-token", "management.tracing.enabled=false")
        .withInitializer { context -> scanGrpcServerConfigs(context as BeanDefinitionRegistry) }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 서버가_공통으로_정한_간격과_호출이_없을_때의_신호를_허용한다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            val server = context.getBean(GrpcServerFactory::class.java).createServer()
            val transport = checkNotNull(ReflectionTestUtils.getField(server, "transportServer"))

            assertThat(ReflectionTestUtils.getField(transport, "permitKeepAliveTimeInNanos"))
                .isEqualTo(GrpcKeepAlive.SERVER_MIN_PING_INTERVAL.toNanos())
            assertThat(ReflectionTestUtils.getField(transport, "permitKeepAliveWithoutCalls")).isEqualTo(true)
        }
    }

    @Test
    fun main_코드는_gRPC_서버를_직접_만들거나_허용_간격을_따로_정하지_않는다() {
        val sources = File("src/main").walk().filter { it.extension in setOf("kt", "java") }.toList()

        assertThat(sources).isNotEmpty()
        assertThat(sources.filter { HAND_BUILT_SERVER.containsMatchIn(it.readText()) }).isEmpty()
    }

    private fun scanGrpcServerConfigs(registry: BeanDefinitionRegistry) {
        val scanned = PaymentServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !GRPC_SERVER_CONFIG.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val GRPC_SERVER_CONFIG = Regex(""".+\.grpc\.GrpcServer\w*Config""")
        val HAND_BUILT_SERVER = Regex("ServerBuilder|GrpcServerFactory|GrpcServerConfigurer|permitKeepAlive")
    }
}
