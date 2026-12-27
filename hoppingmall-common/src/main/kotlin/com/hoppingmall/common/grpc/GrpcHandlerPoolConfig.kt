package com.hoppingmall.common.grpc

import io.grpc.ServerInterceptor
import net.devh.boot.grpc.server.config.GrpcServerProperties
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import java.time.Duration

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor"])
class GrpcHandlerPoolConfig {

    @Bean(destroyMethod = "shutdown")
    fun grpcHandlerPools(declared: ObjectProvider<GrpcHandlerPool>, environment: Environment): GrpcHandlerPools =
        GrpcHandlerPools(declared.orderedStream().toList()) { name, defaultSize ->
            environment.getProperty("$SIZE_KEY_PREFIX$name.size", Int::class.java, defaultSize)
        }

    @Bean
    fun grpcHandlerDrain(
        pools: GrpcHandlerPools,
        serverProperties: ObjectProvider<GrpcServerProperties>,
        context: ApplicationContext
    ): GrpcHandlerDrain =
        GrpcHandlerDrain(pools, serverProperties.ifAvailable?.shutdownGracePeriod ?: DEFAULT_GRACE_PERIOD, context)

    @Bean
    @GrpcGlobalServerInterceptor
    @Order(GrpcInterceptorOrder.HANDLER_POOL)
    fun grpcHandlerPoolServerInterceptor(pools: GrpcHandlerPools): ServerInterceptor =
        GrpcHandlerPoolServerInterceptor(pools)

    private companion object {
        const val SIZE_KEY_PREFIX = "grpc.handler-pool."
        val DEFAULT_GRACE_PERIOD: Duration = Duration.ofSeconds(30)
    }
}
