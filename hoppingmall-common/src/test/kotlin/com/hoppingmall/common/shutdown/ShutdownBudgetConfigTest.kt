package com.hoppingmall.common.shutdown

import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.common.autoconfigure.GrpcCommonCodecAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.config.GrpcServerProperties
import net.devh.boot.grpc.server.serverfactory.GrpcServerLifecycle
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.context.LifecycleAutoConfiguration
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.support.DefaultLifecycleProcessor
import org.springframework.core.Ordered
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.util.ReflectionTestUtils

@DisplayName("종료 단계마다 정한 대기 시간")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ShutdownBudgetConfigTest {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(ShutdownScanConfig::class.java)
        .withConfiguration(AutoConfigurations.of(LifecycleAutoConfiguration::class.java))

    private val serverRunner = runner
        .withConfiguration(
            AutoConfigurations.of(
                GrpcServerAutoConfiguration::class.java,
                GrpcServerFactoryAutoConfiguration::class.java,
                GrpcCommonCodecAutoConfiguration::class.java,
                GrpcClientAutoConfiguration::class.java
            )
        )
        .withBean("producerFactory", DefaultKafkaProducerFactory::class.java, emptyMap<String, Any>())
        .withPropertyValues("grpc.server.port=-1", "grpc.server.in-process-name=shutdown-budget-config-test")

    @ParameterizedTest
    @ValueSource(strings = ["default", "docker", "k8s"])
    fun 단계마다_정한_시간까지만_기다린다(profile: String) {
        serverRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            assertPhaseTimeouts(context)
            assertThat(context.getBean(GrpcServerProperties::class.java).shutdownGracePeriod).isEqualTo(ShutdownBudget.GRPC_CALLS)
            assertThat(ReflectionTestUtils.getField(context.getBean(GrpcServerLifecycle::class.java), "shutdownGracePeriod"))
                .isEqualTo(ShutdownBudget.GRPC_CALLS)
            assertThat(context.getBean(DefaultKafkaProducerFactory::class.java).physicalCloseTimeout)
                .isEqualTo(ShutdownBudget.PRODUCER_CLOSE)
        }
    }

    @Test
    fun 다른_후처리기가_설정_빈을_먼저_만들어도_정한_시간을_넣는다() {
        serverRunner.withUserConfiguration(EarlyUserConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context.getBean(EarlyUser::class.java).propertiesSeenEarly.shutdownGracePeriod)
                .isEqualTo(ShutdownBudget.GRPC_CALLS)
        }
    }

    @Test
    fun gRPC_서버와_Kafka가_없는_서비스도_단계마다_정한_시간까지만_기다린다() {
        runner.withClassLoader(FilteredClassLoader("net.devh", "io.grpc", "org.springframework.kafka", "org.apache.kafka"))
            .run { context ->
                assertThat(context).hasNotFailed()
                assertPhaseTimeouts(context)
                assertThat(context).doesNotHaveBean("grpcServerShutdownBudget")
                assertThat(context).doesNotHaveBean("kafkaProducerShutdownBudget")
            }
    }

    private fun assertPhaseTimeouts(context: AssertableApplicationContext) {
        val processor = context.getBean(DefaultLifecycleProcessor::class.java)
        assertThat(ReflectionTestUtils.getField(processor, "timeoutPerShutdownPhase"))
            .isEqualTo(ShutdownBudget.OTHER_PHASE.toMillis())
        assertThat(ReflectionTestUtils.getField(processor, "timeoutsForShutdownPhases")).isEqualTo(
            mapOf(
                AbstractMessageListenerContainer.DEFAULT_PHASE to ShutdownBudget.KAFKA_LISTENERS.toMillis(),
                WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE to ShutdownBudget.WEB_REQUESTS.toMillis(),
                ThreadPoolTaskScheduler().phase to ShutdownBudget.BACKGROUND_TASKS.toMillis()
            )
        )
    }

    class EarlyUserConfig {
        companion object {
            @Bean
            @JvmStatic
            fun earlyUser(properties: GrpcServerProperties) = EarlyUser(properties)
        }
    }

    class EarlyUser(val propertiesSeenEarly: GrpcServerProperties) : BeanPostProcessor, Ordered {
        override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE
    }

    @Configuration
    @ComponentScan(basePackageClasses = [ShutdownBudget::class])
    class ShutdownScanConfig
}
