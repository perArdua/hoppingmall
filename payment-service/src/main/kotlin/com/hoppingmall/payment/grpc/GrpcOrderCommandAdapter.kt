package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.order.grpc.CloseOrderRequest
import com.hoppingmall.order.grpc.CloseOrderResponse
import com.hoppingmall.order.grpc.OrderCommandServiceGrpc
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.OrderNotClosableException
import com.hoppingmall.payment.port.OrderRefundIncompleteException
import com.hoppingmall.payment.port.OrderToCloseNotFoundException
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import net.devh.boot.grpc.client.inject.GrpcClient
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class GrpcOrderCommandAdapter(
    @GrpcClient("order-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: OrderCommandServiceGrpc.OrderCommandServiceBlockingStub
) : OrderCommandPort {

    @CircuitBreaker(name = "order-command")
    override fun cancelOrder(orderId: Long): Boolean {
        val request = CloseOrderRequest.newBuilder().setOrderId(orderId).build()
        val response = stub.withDeadlineAfter(CLOSE_DEADLINE_SECONDS, TimeUnit.SECONDS).closeOrder(request)
        return when (response.outcomeCase) {
            CloseOrderResponse.OutcomeCase.CLOSED -> true
            CloseOrderResponse.OutcomeCase.NO_ORDER -> throw OrderToCloseNotFoundException(orderId)
            CloseOrderResponse.OutcomeCase.REFUND_INCOMPLETE -> throw OrderRefundIncompleteException(orderId)
            CloseOrderResponse.OutcomeCase.NOT_CLOSABLE -> throw OrderNotClosableException(orderId, response.notClosable.status)
            CloseOrderResponse.OutcomeCase.OUTCOME_NOT_SET, null -> throw RuntimeException("주문 닫기 응답 없음")
        }
    }

    companion object {
        private const val CLOSE_DEADLINE_SECONDS = 5L
    }
}
