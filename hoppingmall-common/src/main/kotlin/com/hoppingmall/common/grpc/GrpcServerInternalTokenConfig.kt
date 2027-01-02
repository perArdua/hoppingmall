package com.hoppingmall.common.grpc

import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor"])
class GrpcServerInternalTokenConfig {

    @Bean
    @GrpcGlobalServerInterceptor
    @Order(GrpcInterceptorOrder.INTERNAL_TOKEN)
    fun internalTokenServerInterceptor(
        @Value("\${internal.service.token}") expectedToken: String
    ): InternalTokenServerInterceptor = InternalTokenServerInterceptor(expectedToken)
}
