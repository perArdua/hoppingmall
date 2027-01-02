package com.hoppingmall.common.grpc

import io.grpc.ClientInterceptor
import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor"])
class GrpcClientRequestContextConfig {

    @Bean
    @GrpcGlobalClientInterceptor
    @Order(GrpcInterceptorOrder.REQUEST_CONTEXT)
    fun grpcRequestContextClientInterceptor(): ClientInterceptor = GrpcRequestContextClientInterceptor()
}
