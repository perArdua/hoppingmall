package com.hoppingmall.common.grpc

import io.grpc.inprocess.InProcessServerBuilder
import net.devh.boot.grpc.server.serverfactory.GrpcServerConfigurer
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.serverfactory.GrpcServerConfigurer"])
class GrpcServerKeepAliveConfig {

    @Bean
    fun grpcServerKeepAliveConfigurer(): GrpcServerConfigurer = GrpcServerConfigurer { builder ->
        if (builder !is InProcessServerBuilder) {
            builder
                .permitKeepAliveTime(GrpcKeepAlive.SERVER_MIN_PING_INTERVAL.toMillis(), TimeUnit.MILLISECONDS)
                .permitKeepAliveWithoutCalls(true)
        }
    }
}
