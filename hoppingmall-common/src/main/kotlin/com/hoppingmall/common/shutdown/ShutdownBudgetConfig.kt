package com.hoppingmall.common.shutdown

import net.devh.boot.grpc.server.config.GrpcServerProperties
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.support.DefaultLifecycleProcessor
import org.springframework.core.Ordered
import org.springframework.core.PriorityOrdered
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import org.springframework.scheduling.concurrent.ExecutorConfigurationSupport

@Configuration(proxyBeanMethods = false)
class ShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun shutdownPhaseBudget() = ShutdownBudgetCustomizer(DefaultLifecycleProcessor::class.java) {
            it.setTimeoutPerShutdownPhase(ShutdownBudget.OTHER_PHASE.toMillis())
            it.setTimeoutsForShutdownPhases(
                mapOf(
                    AbstractMessageListenerContainer.DEFAULT_PHASE to ShutdownBudget.KAFKA_LISTENERS.toMillis(),
                    WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE to ShutdownBudget.WEB_REQUESTS.toMillis(),
                    ExecutorConfigurationSupport.DEFAULT_PHASE to ShutdownBudget.BACKGROUND_TASKS.toMillis()
                )
            )
        }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.config.GrpcServerProperties"])
class GrpcServerShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun grpcServerShutdownBudget() = ShutdownBudgetCustomizer(GrpcServerProperties::class.java) {
            it.shutdownGracePeriod = ShutdownBudget.GRPC_CALLS
        }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["org.springframework.kafka.core.DefaultKafkaProducerFactory"])
class KafkaProducerShutdownBudgetConfig {

    companion object {

        @Bean
        @JvmStatic
        fun kafkaProducerShutdownBudget() = ShutdownBudgetCustomizer(DefaultKafkaProducerFactory::class.java) {
            it.setPhysicalCloseTimeout(ShutdownBudget.PRODUCER_CLOSE.toSeconds().toInt())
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
