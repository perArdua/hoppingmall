package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcClientCallConfig
import com.hoppingmall.common.grpc.GrpcClientKeepAliveConfig
import com.hoppingmall.common.grpc.GrpcClientRequestContextConfig
import com.hoppingmall.order.grpc.GrpcInventoryCommandAdapter
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

@TestConfiguration(proxyBeanMethods = false)
@ImportAutoConfiguration(
    PropertyPlaceholderAutoConfiguration::class,
    AopAutoConfiguration::class,
    CircuitBreakerAutoConfiguration::class,
    RetryAutoConfiguration::class,
    JacksonAutoConfiguration::class,
    GrpcClientAutoConfiguration::class
)
@Import(
    GrpcClientCallConfig::class,
    GrpcClientKeepAliveConfig::class,
    GrpcClientRequestContextConfig::class,
    GrpcInventoryCommandAdapter::class
)
class GrpcCommandTransport {

    @Bean
    fun portFailureReader(): PortFailureReader = GrpcPortFailureReader()

    companion object {
        @Bean
        @JvmStatic
        fun inventoryCallee(channelFactory: ObjectProvider<GrpcChannelFactory>): GrpcCommandCallee =
            GrpcCommandCallee { channelFactory.getObject().createChannel("product-service") }

        @Bean
        @JvmStatic
        fun inventoryCalleeAddress(inventoryCallee: GrpcCommandCallee, environment: ConfigurableEnvironment) =
            BeanFactoryPostProcessor {
                environment.propertySources.addFirst(
                    MapPropertySource(
                        "inventoryCalleeAddress",
                        mapOf("grpc.client.product-service.address" to inventoryCallee.grpcAddress)
                    )
                )
            }
    }
}
