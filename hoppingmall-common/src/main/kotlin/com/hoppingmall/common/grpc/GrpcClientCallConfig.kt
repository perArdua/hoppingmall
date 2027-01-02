package com.hoppingmall.common.grpc

import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor"])
class GrpcClientCallConfig {

    @Bean
    @GrpcGlobalClientInterceptor
    fun deadlineClientInterceptor(): DeadlineClientInterceptor = DeadlineClientInterceptor()

    @Bean
    @GrpcGlobalClientInterceptor
    fun internalTokenClientInterceptor(
        @Value("\${internal.service.token}") token: String
    ): InternalTokenClientInterceptor = InternalTokenClientInterceptor(token)
}
