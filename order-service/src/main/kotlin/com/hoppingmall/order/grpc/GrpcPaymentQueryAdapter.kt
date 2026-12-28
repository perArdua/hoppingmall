package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.payment.grpc.PaymentIdRequest
import com.hoppingmall.payment.grpc.PaymentOrderIdRequest
import com.hoppingmall.payment.grpc.PaymentQueryServiceGrpc
import com.hoppingmall.payment.grpc.PaymentResponse
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class GrpcPaymentQueryAdapter(
    @GrpcClient("payment-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: PaymentQueryServiceGrpc.PaymentQueryServiceBlockingStub
) : PaymentQueryPort {

    private val log = LoggerFactory.getLogger(GrpcPaymentQueryAdapter::class.java)

    @CircuitBreaker(name = "payment-query")
    @Retry(name = "payment-query-grpc", fallbackMethod = "findByOrderIdFallback")
    override fun findByOrderId(orderId: Long): PaymentInfo? =
        try {
            stub.findPaymentByOrderId(
                PaymentOrderIdRequest.newBuilder().setOrderId(orderId).build()
            ).toPaymentInfo()
        } catch (e: StatusRuntimeException) {
            if (e.status.code != Status.Code.NOT_FOUND) throw e
            null
        }

    @CircuitBreaker(name = "payment-query", fallbackMethod = "findByOrderIdOrThrowIfUnavailableFallback")
    @Retry(name = "payment-query-grpc")
    override fun findByOrderIdOrThrowIfUnavailable(orderId: Long): PaymentInfo? =
        try {
            stub.findPaymentByOrderId(
                PaymentOrderIdRequest.newBuilder().setOrderId(orderId).build()
            ).toPaymentInfo()
        } catch (e: StatusRuntimeException) {
            if (e.status.code != Status.Code.NOT_FOUND) throw e
            null
        }

    @CircuitBreaker(name = "payment-query")
    @Retry(name = "payment-query-grpc", fallbackMethod = "findByIdFallback")
    override fun findById(paymentId: Long): PaymentInfo? =
        try {
            stub.findPaymentById(
                PaymentIdRequest.newBuilder().setPaymentId(paymentId).build()
            ).toPaymentInfo()
        } catch (e: StatusRuntimeException) {
            if (e.status.code != Status.Code.NOT_FOUND) throw e
            null
        }

    private fun findByOrderIdFallback(orderId: Long, e: Exception): PaymentInfo? {
        log.warn("CB fallback: 결제 조회 실패 orderId=$orderId", e)
        throw PaymentQueryUnavailableException("결제 조회 실패 orderId=$orderId", e)
    }

    private fun findByOrderIdOrThrowIfUnavailableFallback(orderId: Long, e: Exception): PaymentInfo? {
        log.warn("CB fallback: 결제 조회 불가 orderId=$orderId", e)
        throw PaymentQueryUnavailableException("결제 조회 실패 orderId=$orderId", e)
    }

    private fun findByIdFallback(paymentId: Long, e: Exception): PaymentInfo? {
        log.warn("CB fallback: 결제 조회 실패 paymentId=$paymentId", e)
        throw PaymentQueryUnavailableException("결제 조회 실패 paymentId=$paymentId", e)
    }

    private fun PaymentResponse.toPaymentInfo() = PaymentInfo(
        id = id,
        orderId = orderId,
        amount = amount.toBigDecimalOrNull() ?: BigDecimal.ZERO,
        pointAmount = pointAmount.toBigDecimalOrNull() ?: BigDecimal.ZERO,
        couponId = if (hasCouponId()) couponId else null,
        status = status
    )
}
