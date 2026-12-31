package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPool
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class InventoryCommandHandlerPoolConfig {

    @Bean
    fun inventoryReserveHandlerPool(): GrpcHandlerPool =
        GrpcHandlerPool("inventory-reserve", RESERVE_THREADS, InventoryCommandServiceGrpc.getBatchReserveStockMethod())

    @Bean
    fun inventoryCancelHandlerPool(): GrpcHandlerPool = GrpcHandlerPool(
        "inventory-cancel",
        CANCEL_THREADS,
        InventoryCommandServiceGrpc.getBatchCancelReservationsMethod(),
        InventoryCommandServiceGrpc.getBatchCancelConfirmedReservationsMethod()
    )

    @Bean
    fun productCommandHandlerPool(): GrpcHandlerPool = GrpcHandlerPool(
        "product-command",
        COMMAND_THREADS,
        InventoryCommandServiceGrpc.getBatchConfirmReservationsMethod(),
        InventoryCommandServiceGrpc.getIncreaseStockMethod(),
        ProductStatisticsCommandServiceGrpc.getApplyRefundMethod()
    )

    companion object {
        const val RESERVE_THREADS = 48
        const val CANCEL_THREADS = 112
        const val COMMAND_THREADS = 24
    }
}
