package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.payment.port.OrderSummary
import com.hoppingmall.payment.port.OrderSummaryQueryPort
import com.hoppingmall.payment.port.exception.OrderSummaryQueryFailedException
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class GrpcOrderSummaryQueryAdapter(
    @GrpcClient("order-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub
) : OrderSummaryQueryPort {

    private val log = LoggerFactory.getLogger(GrpcOrderSummaryQueryAdapter::class.java)

    @CircuitBreaker(name = "order-query", fallbackMethod = "findOrderFallback")
    override fun findOrder(orderId: Long): OrderSummary? {
        val response = try {
            stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
                .getOrderSummary(OrderIdRequest.newBuilder().setOrderId(orderId).build())
        } catch (e: StatusRuntimeException) {
            if (e.status.code == Status.Code.NOT_FOUND) return null
            throw e
        }
        return OrderSummary(
            orderId = response.orderId,
            buyerId = response.buyerId,
            totalAmount = response.totalAmount.toBigDecimal(),
            status = response.status
        )
    }

    private fun findOrderFallback(orderId: Long, e: Exception): OrderSummary? {
        log.error("CB fallback: 주문 조회 실패 orderId=$orderId", e)
        throw OrderSummaryQueryFailedException(orderId, e)
    }

    companion object {
        private const val DEADLINE_SECONDS = 5L
    }
}
