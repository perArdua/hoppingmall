package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.product.product.exception.ProductException
import com.hoppingmall.product.product.exception.code.ProductErrorCode
import com.hoppingmall.product.product.port.SellerQueryPort
import com.hoppingmall.user.grpc.SellerByUserIdRequest
import com.hoppingmall.user.grpc.SellerQueryServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class GrpcSellerQueryAdapter(
    @GrpcClient("user-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: SellerQueryServiceGrpc.SellerQueryServiceBlockingStub
) : SellerQueryPort {

    private val log = LoggerFactory.getLogger(GrpcSellerQueryAdapter::class.java)

    @CircuitBreaker(name = "seller-query")
    @Retry(name = "grpc", fallbackMethod = "isApprovedSellerFallback")
    override fun isApprovedSeller(userId: Long): Boolean =
        stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
            .findSellerByUserId(SellerByUserIdRequest.newBuilder().setUserId(userId).build())
            .approvalStatus == APPROVED

    fun isApprovedSellerFallback(userId: Long, e: Exception): Boolean {
        if (e is StatusRuntimeException && e.status.code in NOT_A_SELLER) return false
        log.warn("판매자 조회 실패(재시도 뒤): userId=$userId", e)
        throw ProductException(ProductErrorCode.SELLER_QUERY_UNAVAILABLE).apply { initCause(e) }
    }

    companion object {
        private const val APPROVED = "APPROVED"
        private const val DEADLINE_SECONDS = 2L
        private val NOT_A_SELLER = setOf(Status.Code.NOT_FOUND, Status.Code.INVALID_ARGUMENT)
    }
}
