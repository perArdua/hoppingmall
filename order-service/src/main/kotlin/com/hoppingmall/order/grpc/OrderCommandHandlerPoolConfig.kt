package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPool
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class OrderCommandHandlerPoolConfig {

    @Bean
    fun orderCloseHandlerPool(): GrpcHandlerPool =
        GrpcHandlerPool("order-close", CLOSE_THREADS, OrderCommandServiceGrpc.getCloseOrderMethod())

    companion object {
        const val CLOSE_THREADS = 24
    }
}
