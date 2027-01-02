package com.hoppingmall.common.grpc

import io.grpc.ServerInterceptor
import net.devh.boot.grpc.common.util.InterceptorOrder
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor"])
class GrpcServerErrorLogConfig {

    @Bean
    @GrpcGlobalServerInterceptor
    @Order(InterceptorOrder.ORDER_FIRST)
    fun grpcServerErrorLogInterceptor(): ServerInterceptor = GrpcServerErrorLogInterceptor()
}
