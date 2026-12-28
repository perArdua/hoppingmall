package com.hoppingmall.common.shutdown

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.config.GrpcChannelsProperties
import net.devh.boot.grpc.common.autoconfigure.GrpcCommonCodecAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration
import net.devh.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration
import net.devh.boot.grpc.server.config.GrpcServerProperties
import net.devh.boot.grpc.server.serverfactory.GrpcServerLifecycle
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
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
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.util.ReflectionTestUtils

@DisplayName("종료 단계마다 정한 대기 시간")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ShutdownBudgetConfigTest {

    private val logger = LoggerFactory.getLogger(ShutdownBudget::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attachAppender() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detachAppender() {
        logger.detachAppender(appender)
    }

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
        .withBean(
            "kafkaListenerContainerFactory", ConcurrentKafkaListenerContainerFactory::class.java,
            { ConcurrentKafkaListenerContainerFactory<String, String>() }
        )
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
            assertThat(context.getBean(ConcurrentKafkaListenerContainerFactory::class.java).containerProperties.isStopImmediate)
                .isTrue()
            val channels = context.getBean(GrpcChannelsProperties::class.java)
            assertThat(listOf("order-service", "선언하지 않은 채널").map { channels.getChannel(it).shutdownGracePeriod })
                .containsOnly(ShutdownBudget.GRPC_CHANNELS)
        }
    }

    @Test
    fun 설정한_값을_덮으면_키와_값과_덮은_시간을_경고로_남긴다() {
        serverRunner.withPropertyValues(
            "spring.lifecycle.timeout-per-shutdown-phase=40s",
            "grpc.server.shutdown-grace-period=41s",
            "grpc.client.order-service.shutdown-grace-period=42s"
        ).run { context ->
            assertThat(context).hasNotFailed()
            assertPhaseTimeouts(context)
            assertThat(context.getBean(GrpcServerProperties::class.java).shutdownGracePeriod).isEqualTo(ShutdownBudget.GRPC_CALLS)
            assertThat(context.getBean(GrpcChannelsProperties::class.java).getChannel("order-service").shutdownGracePeriod)
                .isEqualTo(ShutdownBudget.GRPC_CHANNELS)
            assertThat(warnings()).satisfiesExactlyInAnyOrder(
                {
                    assertThat(it).startsWith(
                        "ShutdownSettingIgnored: key=spring.lifecycle.timeout-per-shutdown-phase, value=40s, budget=PT2S"
                    )
                },
                {
                    assertThat(it).isEqualTo(
                        "ShutdownSettingIgnored: key=grpc.server.shutdown-grace-period, value=41s, budget=PT10S"
                    )
                },
                {
                    assertThat(it).isEqualTo(
                        "ShutdownSettingIgnored: key=grpc.client.order-service.shutdown-grace-period, value=42s, budget=PT2S"
                    )
                }
            )
        }
    }

    @Test
    fun 정한_값과_같은_값을_줘도_듣지_않는_설정이라고_알린다() {
        serverRunner.withPropertyValues(
            "grpc.server.shutdown-grace-period=10s",
            "grpc.client.order-service.shutdown-grace-period=2s"
        ).run {
            assertThat(warnings()).containsExactlyInAnyOrder(
                "ShutdownSettingIgnored: key=grpc.server.shutdown-grace-period, value=10s, budget=PT10S",
                "ShutdownSettingIgnored: key=grpc.client.order-service.shutdown-grace-period, value=2s, budget=PT2S"
            )
        }
    }

    @Test
    fun 환경_변수로_준_값을_덮어도_경고를_남기고_준_값이_없으면_남기지_않는다() {
        serverRunner.run { assertThat(warnings()).isEmpty() }

        serverRunner.withInitializer { context ->
            context.environment.propertySources.addFirst(
                SystemEnvironmentPropertySource(
                    "test-systemEnvironment", mapOf("GRPC_SERVER_SHUTDOWNGRACEPERIOD" to "43s")
                )
            )
        }.run { context ->
            assertThat(context.getBean(GrpcServerProperties::class.java).shutdownGracePeriod).isEqualTo(ShutdownBudget.GRPC_CALLS)
            assertThat(warnings()).containsExactly(
                "ShutdownSettingIgnored: key=grpc.server.shutdown-grace-period, value=43s, budget=PT10S"
            )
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
                assertThat(context).doesNotHaveBean("grpcClientShutdownBudget")
                assertThat(context).doesNotHaveBean("kafkaProducerShutdownBudget")
                assertThat(context).doesNotHaveBean("kafkaListenerStopAfterCurrentRecord")
            }
    }

    private fun warnings(): List<String> = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }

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
