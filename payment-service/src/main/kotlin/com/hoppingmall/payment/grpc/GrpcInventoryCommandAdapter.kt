package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import net.devh.boot.grpc.client.inject.GrpcClient
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class GrpcInventoryCommandAdapter(
    @GrpcClient("product-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub
) : InventoryCommandPort {

    @CircuitBreaker(name = "inventory-command")
    override fun increaseStock(productId: Long, quantity: Int, requestKey: String) {
        stub.withDeadlineAfter(INCREASE_DEADLINE_SECONDS, TimeUnit.SECONDS).increaseStock(
            IncreaseStockRequest.newBuilder()
                .setProductId(productId)
                .setQuantity(quantity)
                .setRequestKey(requestKey)
                .build()
        )
    }

    companion object {
        private const val INCREASE_DEADLINE_SECONDS = 5L
    }
}
