package com.hoppingmall.settlement.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.common.grpc.GrpcRequestAnswerPredicate
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.SellerPeriodRequest
import com.hoppingmall.settlement.exception.ServiceCommunicationException
import com.hoppingmall.settlement.exception.ServiceRequestRejectedException
import com.hoppingmall.settlement.port.RefundInfo
import com.hoppingmall.settlement.port.RefundQueryPort
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

@Component
class GrpcRefundQueryAdapter(
    @GrpcClient("order-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub
) : RefundQueryPort {

    private val logger = LoggerFactory.getLogger(GrpcRefundQueryAdapter::class.java)

    private val requestAnswer = GrpcRequestAnswerPredicate()

    @CircuitBreaker(name = "refund-query", fallbackMethod = "findCompletedBySellerAndPeriodFallback")
    override fun findCompletedBySellerAndPeriod(
        sellerId: Long,
        startDate: LocalDateTime,
        endDate: LocalDateTime
    ): List<RefundInfo> {
        val response = stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS).findCompletedRefundsBySellerAndPeriod(
            SellerPeriodRequest.newBuilder()
                .setSellerUserId(sellerId)
                .setPeriodStart(startDate.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                .setPeriodEnd(endDate.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                .build()
        )
        return response.refundsList.map {
            val returnShippingFee = it.returnShippingFee.toBigDecimal()
            RefundInfo(
                id = it.refundId,
                refundAmount = it.refundAmount.toBigDecimal().add(returnShippingFee),
                returnShippingFee = returnShippingFee
            )
        }
    }

    fun findCompletedBySellerAndPeriodFallback(
        sellerId: Long,
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        e: Exception
    ): List<RefundInfo> {
        logger.error("CB fallback: order-service 완료 환불 조회 실패 sellerId=$sellerId", e)
        if (requestAnswer.test(e)) {
            throw ServiceRequestRejectedException("order-service 완료 환불 조회 거절: ${e.message}")
        }
        throw ServiceCommunicationException("order-service 완료 환불 조회 실패: ${e.message}")
    }

    companion object {
        private const val DEADLINE_SECONDS = 10L
    }
}
