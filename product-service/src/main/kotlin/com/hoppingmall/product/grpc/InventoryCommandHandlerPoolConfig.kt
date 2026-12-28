package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPool
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class InventoryCommandHandlerPoolConfig {

    @Bean
    fun inventoryReserveHandlerPool(): GrpcHandlerPool =
        GrpcHandlerPool("inventory-reserve", RESERVE_THREADS, InventoryCommandServiceGrpc.getBatchReserveStockMethod())

    companion object {
        const val RESERVE_THREADS = 48
    }
}
