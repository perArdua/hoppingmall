package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.product.statistics.port.OrderItemInfo
import com.hoppingmall.product.statistics.port.OrderItemQueryPort
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import net.devh.boot.grpc.client.inject.GrpcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class GrpcOrderItemQueryAdapter(
    @GrpcClient("order-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub
) : OrderItemQueryPort {

    @CircuitBreaker(name = "order-item-query")
    @Retry(name = "grpc")
    override fun findByOrderId(orderId: Long): List<OrderItemInfo> {
        val response = stub.findOrderItemsByOrderId(
            OrderIdRequest.newBuilder().setOrderId(orderId).build()
        )
        return response.itemsList.map {
            OrderItemInfo(
                id = it.id,
                orderId = it.orderId,
                productId = it.productId,
                quantity = it.quantity,
                totalPrice = it.totalPrice.toBigDecimalOrNull() ?: BigDecimal.ZERO
            )
        }
    }
}
