package com.hoppingmall.common.grpc

import net.devh.boot.grpc.client.channelfactory.GrpcChannelConfigurer
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.client.channelfactory.GrpcChannelConfigurer"])
class GrpcClientKeepAliveConfig {

    @Bean
    fun grpcClientKeepAliveConfigurer(): GrpcChannelConfigurer = GrpcChannelConfigurer { builder, _ ->
        builder
            .keepAliveTime(GrpcKeepAlive.CLIENT_PING_INTERVAL.toMillis(), TimeUnit.MILLISECONDS)
            .keepAliveTimeout(GrpcKeepAlive.CLIENT_PING_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
            .keepAliveWithoutCalls(false)
    }
}
