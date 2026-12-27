package com.hoppingmall.payment.port

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistrar

@TestConfiguration(proxyBeanMethods = false)
@Import(HttpCommandClientConfig::class, HttpInventoryCommandAdapter::class, HttpProductStatisticsAdapter::class)
class HttpProductCommandTransport {

    @Bean
    fun productCallee(): HttpCommandCallee = HttpCommandCallee()

    @Bean
    fun productAddress(productCallee: HttpCommandCallee) = DynamicPropertyRegistrar {
        it.add("services.product-service.url") { productCallee.url }
    }

    @Bean
    fun productFailureReader(): PortFailureReader = HttpPortFailureReader
}
