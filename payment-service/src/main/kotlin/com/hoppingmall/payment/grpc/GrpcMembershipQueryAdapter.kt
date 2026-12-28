package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.payment.port.MembershipQueryPort
import com.hoppingmall.user.grpc.MembershipQueryServiceGrpc
import com.hoppingmall.user.grpc.UserIdRequest
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker
import io.github.resilience4j.retry.annotation.Retry
import io.grpc.StatusRuntimeException
import net.devh.boot.grpc.client.inject.GrpcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class GrpcMembershipQueryAdapter(
    @GrpcClient("user-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: MembershipQueryServiceGrpc.MembershipQueryServiceBlockingStub
) : MembershipQueryPort {

    private val log = LoggerFactory.getLogger(GrpcMembershipQueryAdapter::class.java)

    @CircuitBreaker(name = "membership-query")
    @Retry(name = "grpc", fallbackMethod = "getPointEarningRateFallback")
    override fun getPointEarningRate(userId: Long): BigDecimal {
        val response = stub.getPointEarningRate(
            UserIdRequest.newBuilder().setUserId(userId).build()
        )
        return response.earningRate.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    private fun getPointEarningRateFallback(userId: Long, e: Exception): BigDecimal {
        log.warn("CB fallback: 멤버십 적립률 조회 실패 userId=$userId", e)
        return BigDecimal("0.01")
    }
}
