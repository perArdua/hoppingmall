package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPoolServerInterceptor
import com.hoppingmall.common.grpc.GrpcHandlerPools
import com.hoppingmall.common.grpc.GrpcRequestContextServerInterceptor
import com.hoppingmall.common.grpc.GrpcServerErrorLogInterceptor
import com.hoppingmall.common.grpc.GrpcServerExceptionMappingInterceptor
import io.grpc.BindableService
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.TimeUnit

class InventoryCommandTestServer(
    vararg services: BindableService,
    reserveThreads: Int = InventoryCommandHandlerPoolConfig.RESERVE_THREADS,
    outerInterceptors: List<ServerInterceptor> = emptyList()
) : AutoCloseable {

    val pools = GrpcHandlerPools(listOf(InventoryCommandHandlerPoolConfig().inventoryReserveHandlerPool())) { name, defaultSize ->
        if (name == RESERVE_POOL) reserveThreads else defaultSize
    }

    private val interceptors = outerInterceptors + listOf(
        GrpcServerErrorLogInterceptor(),
        GrpcRequestContextServerInterceptor("product-service"),
        GrpcServerExceptionMappingInterceptor(),
        GrpcHandlerPoolServerInterceptor(pools)
    )

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress(LOOPBACK, 0))
        .apply { services.forEach { addService(ServerInterceptors.interceptForward(it, interceptors)) } }
        .build()
        .start()

    val channel: ManagedChannel = NettyChannelBuilder.forAddress(LOOPBACK, server.port).usePlaintext().build()

    fun stub(deadline: Duration? = null): InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub =
        InventoryCommandServiceGrpc.newBlockingStub(channel)
            .let { if (deadline == null) it else it.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS) }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
        server.awaitTermination(10, TimeUnit.SECONDS)
        pools.shutdown()
    }

    companion object {
        const val RESERVE_POOL = "inventory-reserve"
        private const val LOOPBACK = "127.0.0.1"

        fun reserveRequest(requestKey: String, vararg items: Pair<Long, Int>): BatchReserveStockRequest = batchReserveStockRequest {
            this.requestKey = requestKey
            this.items.addAll(
                items.map { (product, count) ->
                    BatchReserveStockRequestKt.item {
                        productId = product
                        quantity = count
                    }
                }
            )
        }
    }
}
