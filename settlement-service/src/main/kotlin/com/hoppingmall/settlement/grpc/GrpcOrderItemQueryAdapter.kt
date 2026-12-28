package com.hoppingmall.settlement.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.common.grpc.GrpcRequestAnswerPredicate
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.SellerPeriodRequest
import com.hoppingmall.settlement.exception.ServiceCommunicationException
import com.hoppingmall.settlement.exception.ServiceRequestRejectedException
import com.hoppingmall.settlement.port.OrderItemInfo
import com.hoppingmall.settlement.port.OrderItemQueryPort
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

@Component
class GrpcOrderItemQueryAdapter(
    @GrpcClient("order-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub
) : OrderItemQueryPort {

    private val logger = LoggerFactory.getLogger(GrpcOrderItemQueryAdapter::class.java)

    private val requestAnswer = GrpcRequestAnswerPredicate()

    @CircuitBreaker(name = "order-item-query", fallbackMethod = "findDeliveredItemsBySellerAndPeriodFallback")
    override fun findDeliveredItemsBySellerAndPeriod(
        sellerId: Long,
        startDate: LocalDateTime,
        endDate: LocalDateTime
    ): List<OrderItemInfo> {
        val response = stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS).findDeliveredItemsBySellerAndPeriod(
            SellerPeriodRequest.newBuilder()
                .setSellerUserId(sellerId)
                .setPeriodStart(startDate.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                .setPeriodEnd(endDate.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                .build()
        )
        return response.itemsList.map { it.toOrderItemInfo() }
    }

    private fun findDeliveredItemsBySellerAndPeriodFallback(
        sellerId: Long,
        startDate: LocalDateTime,
        endDate: LocalDateTime,
        e: Exception
    ): List<OrderItemInfo> {
        logger.error("CB fallback: order-service 배송완료 주문상품 조회 실패 sellerId=$sellerId", e)
        if (requestAnswer.test(e)) {
            throw ServiceRequestRejectedException("order-service 배송완료 주문상품 조회 거절: ${e.message}")
        }
        throw ServiceCommunicationException("order-service 배송완료 주문상품 조회 실패: ${e.message}")
    }

    private fun OrderItemResponse.toOrderItemInfo() = OrderItemInfo(
        id = id,
        orderId = orderId,
        sellerId = sellerId,
        productId = productId,
        productName = productName,
        productPrice = productPrice.toBigDecimal(),
        quantity = quantity,
        totalPrice = totalPrice.toBigDecimal()
    )

    companion object {
        private const val DEADLINE_SECONDS = 10L
    }
}
