package com.hoppingmall.settlement.port

import com.hoppingmall.user.grpc.SellerByUserIdRequest
import com.hoppingmall.user.grpc.SellerResponse
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName

@DisplayName("애플리케이션이 만든 gRPC 채널로 묻는 판매자 조회가 지키는 약속")
class GrpcSellerQueryPortContractTest : SellerQueryPortContract() {

    override val port: SellerQueryPort
        get() = context.sellers()

    override val callee: GrpcQueryCallee
        get() = context.callee

    override val circuitBreakerRegistry: CircuitBreakerRegistry
        get() = context.circuitBreakerRegistry

    override fun calleeAnswers(sellerId: Long, userId: Long, approvalStatus: String) = callee.answers(
        SellerResponse.newBuilder()
            .setId(sellerId)
            .setUserId(userId)
            .setBusinessNumber("123-45-67890")
            .setApprovalStatus(approvalStatus)
            .build()
            .toByteArray()
    )

    override fun userIdsAsked(): List<Long> = callee.calls.map {
        assertThat(it.rpc).isEqualTo("FindSellerByUserId")
        SellerByUserIdRequest.parseFrom(it.message).userId
    }

    companion object {
        private lateinit var context: GrpcSettlementQueryContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            context = GrpcSettlementQueryContext()
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
        }
    }
}
