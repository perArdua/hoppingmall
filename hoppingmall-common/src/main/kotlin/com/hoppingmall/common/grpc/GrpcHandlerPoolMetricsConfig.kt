package com.hoppingmall.common.grpc

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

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
                ExecutorServiceMetrics(executor, "${GrpcHandlerPools.THREAD_NAME_PREFIX}$name", emptyList()).bindTo(registry)
            }
        }
    }
}
