package com.hoppingmall.common.shutdown

import net.devh.boot.grpc.client.config.GrpcChannelsProperties
import net.devh.boot.grpc.server.config.GrpcServerProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.support.DefaultLifecycleProcessor
import org.springframework.core.Ordered
import org.springframework.core.PriorityOrdered
import org.springframework.core.env.Environment
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import org.springframework.scheduling.concurrent.ExecutorConfigurationSupport

@Configuration(proxyBeanMethods = false)
class ShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun shutdownPhaseBudget(environment: Environment) =
            ShutdownBudgetCustomizer(DefaultLifecycleProcessor::class.java) {
                val phases = mapOf(
                    AbstractMessageListenerContainer.DEFAULT_PHASE to ShutdownBudget.KAFKA_LISTENERS,
                    WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE to ShutdownBudget.WEB_REQUESTS,
                    ExecutorConfigurationSupport.DEFAULT_PHASE to ShutdownBudget.BACKGROUND_TASKS
                )
                IgnoredShutdownSetting.warnIfSet(
                    environment,
                    "spring.lifecycle.timeout-per-shutdown-phase",
                    "${ShutdownBudget.OTHER_PHASE}, by phase $phases"
                )
                it.setTimeoutPerShutdownPhase(ShutdownBudget.OTHER_PHASE.toMillis())
                it.setTimeoutsForShutdownPhases(phases.mapValues { (_, timeout) -> timeout.toMillis() })
            }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.config.GrpcServerProperties"])
class GrpcServerShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun grpcServerShutdownBudget(environment: Environment) =
            ShutdownBudgetCustomizer(GrpcServerProperties::class.java) {
                if (it.shutdownGracePeriod != ShutdownBudget.GRPC_CALLS) {
                    IgnoredShutdownSetting.warnIfSet(
                        environment, "grpc.server.shutdown-grace-period", ShutdownBudget.GRPC_CALLS
                    )
                }
                it.shutdownGracePeriod = ShutdownBudget.GRPC_CALLS
            }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.client.config.GrpcChannelsProperties"])
class GrpcClientShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun grpcClientShutdownBudget(environment: Environment) =
            ShutdownBudgetCustomizer(GrpcChannelsProperties::class.java) { properties ->
                val channels = properties.client + (GrpcChannelsProperties.GLOBAL_PROPERTIES_KEY to properties.globalChannel)
                channels.forEach { (name, channel) ->
                    if (channel.shutdownGracePeriod != ShutdownBudget.GRPC_CHANNELS) {
                        IgnoredShutdownSetting.warnIfSet(
                            environment, "grpc.client.$name.shutdown-grace-period", ShutdownBudget.GRPC_CHANNELS
                        )
                    }
                    channel.shutdownGracePeriod = ShutdownBudget.GRPC_CHANNELS
                }
            }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["org.springframework.kafka.core.DefaultKafkaProducerFactory"])
class KafkaShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun kafkaProducerShutdownBudget() = ShutdownBudgetCustomizer(DefaultKafkaProducerFactory::class.java) {
            it.setPhysicalCloseTimeout(ShutdownBudget.PRODUCER_CLOSE.toSeconds().toInt())
        }

        @Bean
        @JvmStatic
        fun kafkaListenerStopAfterCurrentRecord() =
            ShutdownBudgetCustomizer(AbstractKafkaListenerContainerFactory::class.java) {
                it.containerProperties.isStopImmediate = true
            }
    }
}

class ShutdownBudgetCustomizer<T : Any>(
    private val type: Class<T>,
    private val customize: (T) -> Unit
) : BeanPostProcessor, PriorityOrdered {

    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
        if (type.isInstance(bean)) customize(type.cast(bean))
        return bean
    }

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE
}

private object IgnoredShutdownSetting {

    private val log = LoggerFactory.getLogger(ShutdownBudget::class.java)

    fun warnIfSet(environment: Environment, key: String, budget: Any) {
        val name = ConfigurationPropertyName.adapt(key.lowercase(), '.')
        Binder.get(environment).bind(name, Bindable.of(String::class.java)).ifBound { value ->
            log.warn("ShutdownSettingIgnored: key={}, value={}, budget={}", key, value, budget)
        }
    }
}
