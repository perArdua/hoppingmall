package com.hoppingmall.payment.grpc

import com.hoppingmall.mall.membership.grpc.EarningRateResponse
import com.hoppingmall.mall.membership.grpc.MembershipQueryServiceGrpc
import com.hoppingmall.mall.membership.grpc.UserIdRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal

@DisplayName("GrpcMembershipQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcMembershipQueryAdapterTest {

    private val stub: MembershipQueryServiceGrpc.MembershipQueryServiceBlockingStub = mock()
    private val adapter = GrpcMembershipQueryAdapter(stub)

    @Test
    fun 적립률_조회는_사용자_id를_보내고_응답의_적립률을_돌려준다() {
        whenever(stub.getPointEarningRate(UserIdRequest.newBuilder().setUserId(USER_ID).build()))
            .thenReturn(EarningRateResponse.newBuilder().setEarningRate("0.05").build())

        val rate = adapter.getPointEarningRate(USER_ID)

        assertThat(rate).isEqualByComparingTo(BigDecimal("0.05"))
    }

    companion object {
        private const val USER_ID = 3L
    }
}
