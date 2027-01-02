package com.hoppingmall.common.grpc

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(
    name = [
        "net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor",
        "io.micrometer.core.instrument.MeterRegistry"
    ]
)
class GrpcHandlerPoolMetricsConfig {

    @Bean
    fun grpcHandlerPoolMetricsInitializer(
        pools: GrpcHandlerPools,
        meterRegistry: ObjectProvider<MeterRegistry>
    ): SmartInitializingSingleton = SmartInitializingSingleton {
        meterRegistry.ifAvailable { registry ->
            pools.executors.forEach { (name, executor) ->
                ExecutorServiceMetrics(executor, metricName(name), emptyList()).bindTo(registry)
            }
            val queueTimers = pools.executors.keys.associateWith { queueTimer(it, registry) }
            pools.recordQueueTimes { pool, nanos -> queueTimers.getValue(pool).record(nanos, TimeUnit.NANOSECONDS) }
        }
    }

    private fun queueTimer(pool: String, registry: MeterRegistry): Timer = Timer.builder(QUEUE_TIME)
        .description("The time a call waited in the queue before a thread of the pool took it")
        .tag("name", metricName(pool))
        .publishPercentileHistogram()
        .minimumExpectedValue(Duration.ofMillis(1))
        .maximumExpectedValue(Duration.ofSeconds(10))
        .register(registry)

    private fun metricName(pool: String): String = "${GrpcHandlerPools.THREAD_NAME_PREFIX}$pool"

    private companion object {
        const val QUEUE_TIME = "executor.idle"
    }
}
