package com.hoppingmall.settlement.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.common.grpc.GrpcRequestAnswerPredicate
import com.hoppingmall.settlement.exception.ServiceCommunicationException
import com.hoppingmall.settlement.exception.ServiceRequestRejectedException
import com.hoppingmall.settlement.port.SellerInfo
import com.hoppingmall.settlement.port.SellerQueryPort
import com.hoppingmall.user.grpc.SellerByUserIdRequest
import com.hoppingmall.user.grpc.SellerQueryServiceGrpc
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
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

    private val logger = LoggerFactory.getLogger(GrpcSellerQueryAdapter::class.java)

    private val requestAnswer = GrpcRequestAnswerPredicate()

    @CircuitBreaker(name = "seller-query", fallbackMethod = "findByUserIdFallback")
    override fun findByUserId(userId: Long): SellerInfo? {
        val seller = try {
            stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
                .findSellerByUserId(SellerByUserIdRequest.newBuilder().setUserId(userId).build())
        } catch (e: StatusRuntimeException) {
            if (e.status.code == Status.Code.NOT_FOUND) return null
            throw e
        }
        return SellerInfo(id = seller.id, userId = seller.userId, approved = seller.approvalStatus == APPROVED)
    }

    private fun findByUserIdFallback(userId: Long, e: Exception): SellerInfo? {
        logger.error("CB fallback: user-service 판매자 조회 실패 userId=$userId", e)
        if (requestAnswer.test(e)) {
            throw ServiceRequestRejectedException("user-service 판매자 조회 거절: ${e.message}")
        }
        throw ServiceCommunicationException("user-service 판매자 조회 실패: ${e.message}")
    }

    companion object {
        private const val APPROVED = "APPROVED"
        private const val DEADLINE_SECONDS = 10L
    }
}
