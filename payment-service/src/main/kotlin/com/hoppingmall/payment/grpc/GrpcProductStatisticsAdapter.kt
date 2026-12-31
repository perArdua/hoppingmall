package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.product.grpc.ApplyRefundRequest
import com.hoppingmall.product.grpc.ProductStatisticsCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import net.devh.boot.grpc.client.inject.GrpcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

@Component
class GrpcProductStatisticsAdapter(
    @GrpcClient("product-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: ProductStatisticsCommandServiceGrpc.ProductStatisticsCommandServiceBlockingStub
) : ProductStatisticsPort {

    @CircuitBreaker(name = "product-statistics-command")
    override fun incrementRefundStats(productId: Long, quantity: Long, amount: BigDecimal, requestKey: String) {
        applyRefund(productId, quantity, amount, null, requestKey)
    }

    @CircuitBreaker(name = "product-statistics-command")
    override fun incrementRefundStats(
        productId: Long,
        quantity: Long,
        amount: BigDecimal,
        productPrice: BigDecimal,
        requestKey: String
    ) {
        applyRefund(productId, quantity, amount, productPrice, requestKey)
    }

    private fun applyRefund(
        productId: Long,
        quantity: Long,
        amount: BigDecimal,
        productPrice: BigDecimal?,
        requestKey: String
    ) {
        val request = ApplyRefundRequest.newBuilder()
            .setProductId(productId)
            .setQuantity(quantity)
            .setAmount(amount.toPlainString())
            .setRequestKey(requestKey)
        productPrice?.let { request.setProductPrice(it.toPlainString()) }
        stub.withDeadlineAfter(REFUND_DEADLINE_SECONDS, TimeUnit.SECONDS).applyRefund(request.build())
    }

    companion object {
        private const val REFUND_DEADLINE_SECONDS = 5L
    }
}
