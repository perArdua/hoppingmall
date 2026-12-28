package com.hoppingmall.payment.port

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistrar

@TestConfiguration(proxyBeanMethods = false)
@Import(HttpCommandClientConfig::class, HttpOrderCommandAdapter::class)
class HttpOrderCommandTransport {

    @Bean
    fun orderCallee(): HttpCommandCallee = HttpCommandCallee()

    @Bean
    fun orderAddress(orderCallee: HttpCommandCallee) = DynamicPropertyRegistrar {
        it.add("services.order-service.url") { orderCallee.url }
    }

    @Bean
    fun orderFailureReader(): PortFailureReader = HttpPortFailureReader
}
