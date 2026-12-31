package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.GrpcKeepAlive
import com.hoppingmall.order.OrderServiceApplication
import com.hoppingmall.order.port.HttpInventoryCommandAdapter
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.test.util.ReflectionTestUtils
import java.io.File

@DisplayName("order-service gRPC 채널의 keepalive")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcClientKeepAliveRegistrationTest {

    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(GrpcClientAutoConfiguration::class.java))
        .withPropertyValues("internal.service.token=test-internal-token", "management.tracing.enabled=false")
        .withBean(HttpInventoryCommandAdapter::class.java, { mock() })
        .withInitializer { context -> scanGrpcClients(context as BeanDefinitionRegistry) }

    private val sources = File("src/main").walk().filter { it.extension in setOf("kt", "java") }.map { it.readText() }.toList()

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 모든_채널이_공통으로_정한_간격과_시간으로_상대를_확인한다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            val channels = channelsOf(context.getBean(GrpcChannelFactory::class.java))

            assertThat(channels.keys).isNotEmpty().isEqualTo(clientNamesInMainCode())
            assertThat(channels.values).allSatisfy { channel ->
                val transportFactory = fieldOf(fieldOf(channel, "delegate"), "originalTransportFactory")
                assertThat(fieldOf(transportFactory, "keepAliveTimeNanos"))
                    .isEqualTo(GrpcKeepAlive.CLIENT_PING_INTERVAL.toNanos())
                assertThat(fieldOf(transportFactory, "keepAliveTimeoutNanos"))
                    .isEqualTo(GrpcKeepAlive.CLIENT_PING_TIMEOUT.toNanos())
                assertThat(fieldOf(transportFactory, "keepAliveWithoutCalls")).isEqualTo(false)
            }
        }
    }

    @Test
    fun main_코드는_gRPC_채널을_직접_만들거나_keepalive를_따로_정하지_않는다() {
        assertThat(sources).isNotEmpty().noneMatch { HAND_BUILT_CHANNEL.containsMatchIn(it) }
    }

    @Test
    fun main_코드는_gRPC_채널_이름을_문자열로_바로_적는다() {
        assertThat(sources).noneMatch { UNREADABLE_CLIENT_NAME.containsMatchIn(it) }
    }

    private fun clientNamesInMainCode(): Set<String> =
        sources.flatMap { source -> CLIENT_NAME.findAll(source).map { it.groupValues[1] } }.toSet()

    @Suppress("UNCHECKED_CAST")
    private fun channelsOf(factory: GrpcChannelFactory): Map<String, Any> =
        fieldOf(fieldOf(factory, "alternativeChannelFactory"), "channels") as Map<String, Any>

    private fun fieldOf(target: Any, name: String): Any = checkNotNull(ReflectionTestUtils.getField(target, name))

    private fun scanGrpcClients(registry: BeanDefinitionRegistry) {
        val scanned = OrderServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !GRPC_CLIENT_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val GRPC_CLIENT_CLASS = Regex(""".+\.grpc\.Grpc(\w+Adapter|Client\w*Config)""")
        val CLIENT_NAME = Regex("""\bGrpcClient\s*\(\s*(?:value\s*=\s*)?"([^"]+)"""")
        val UNREADABLE_CLIENT_NAME = Regex("""\bGrpcClient(?:\s+as\b|\s*\(\s*+(?!(?:value\s*=\s*)?"))""")
        val HAND_BUILT_CHANNEL = Regex("ChannelBuilder|GrpcChannelFactory|GrpcChannelConfigurer|keepAlive|idleTimeout")
    }
}
