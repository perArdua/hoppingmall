package com.hoppingmall.common.grpc

import io.grpc.ServerInterceptor
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor"])
class GrpcServerRequestContextConfig {

    @Bean
    @GrpcGlobalServerInterceptor
    @Order(GrpcInterceptorOrder.REQUEST_CONTEXT)
    fun grpcRequestContextServerInterceptor(
        @Value("\${spring.application.name:unknown}") serviceName: String
    ): ServerInterceptor = GrpcRequestContextServerInterceptor(serviceName)
}
