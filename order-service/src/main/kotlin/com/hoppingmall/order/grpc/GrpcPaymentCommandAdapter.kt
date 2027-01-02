package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.order.port.PaymentCancelPendingException
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentCommandPort
import com.hoppingmall.order.port.PaymentNotCancellableException
import com.hoppingmall.payment.grpc.CancelPaymentByOrderRequest
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse
import com.hoppingmall.payment.grpc.PaymentCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class GrpcPaymentCommandAdapter(
    @GrpcClient("payment-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: PaymentCommandServiceGrpc.PaymentCommandServiceBlockingStub
) : PaymentCommandPort {

    private val log = LoggerFactory.getLogger(GrpcPaymentCommandAdapter::class.java)

    @CircuitBreaker(name = "payment-command", fallbackMethod = "cancelPaymentFallback")
    override fun cancelPayment(orderId: Long): PaymentCancellationResult {
        val request = CancelPaymentByOrderRequest.newBuilder().setOrderId(orderId).build()
        val response = stub.withDeadlineAfter(CANCEL_DEADLINE_SECONDS, TimeUnit.SECONDS).cancelPaymentByOrder(request)
        return when (response.outcomeCase) {
            CancelPaymentByOrderResponse.OutcomeCase.CANCELLED -> PaymentCancellationResult.CANCELLED
            CancelPaymentByOrderResponse.OutcomeCase.NO_PAYMENT -> PaymentCancellationResult.NOT_FOUND
            CancelPaymentByOrderResponse.OutcomeCase.PENDING -> throw PaymentCancelPendingException()
            CancelPaymentByOrderResponse.OutcomeCase.NOT_CANCELLABLE ->
                throw PaymentNotCancellableException(response.notCancellable.status)
            CancelPaymentByOrderResponse.OutcomeCase.OUTCOME_NOT_SET, null -> throw RuntimeException("결제 취소 응답 없음")
        }
    }

    fun cancelPaymentFallback(orderId: Long, e: Exception): PaymentCancellationResult {
        log.warn("CB fallback: 결제 취소 실패 orderId={}, cause={}", orderId, e.toString())
        return PaymentCancellationResult.FAILED
    }

    companion object {
        private const val CANCEL_DEADLINE_SECONDS = 5L
    }
}
