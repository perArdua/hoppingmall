package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcClientCallConfig
import com.hoppingmall.common.grpc.GrpcClientKeepAliveConfig
import com.hoppingmall.common.grpc.GrpcClientRequestContextConfig
import com.hoppingmall.order.grpc.GrpcPaymentCommandAdapter
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import net.devh.boot.grpc.client.channelfactory.GrpcChannelFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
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
    GrpcClientAutoConfiguration::class
)
@Import(
    GrpcClientCallConfig::class,
    GrpcClientKeepAliveConfig::class,
    GrpcClientRequestContextConfig::class,
    GrpcPaymentCommandAdapter::class
)
class GrpcPaymentCommandTransport {

    companion object {
        @Bean
        @JvmStatic
        fun paymentCallee(channelFactory: ObjectProvider<GrpcChannelFactory>): GrpcPaymentCallee =
            GrpcPaymentCallee { channelFactory.getObject().createChannel("payment-service") }

        @Bean
        @JvmStatic
        fun paymentCalleeAddress(paymentCallee: GrpcPaymentCallee, environment: ConfigurableEnvironment) =
            BeanFactoryPostProcessor {
                environment.propertySources.addFirst(
                    MapPropertySource(
                        "paymentCalleeAddress",
                        mapOf("grpc.client.payment-service.address" to paymentCallee.address)
                    )
                )
            }
    }
}
