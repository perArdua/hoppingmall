package com.hoppingmall.product.internal

import com.hoppingmall.product.grpc.GrpcProductStatisticsCommandService
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import com.hoppingmall.product.grpc.applyRefundRequest
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@DisplayName("gRPC로 받는 환불 통계가 지키는 약속")
class GrpcRefundStatisticsEntryContractTest : RefundStatisticsEntryContract() {

    private val server = InventoryCommandTestServer(
        GrpcProductStatisticsCommandService(productStatisticsCommandService, appliedRequestKeyGuard)
    )

    override val caller = GrpcRefundStatisticsCaller(server)

    @AfterEach
    fun stopServer() = server.close()

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun 수량이_0이거나_음수면_더하지_않고_거절한다(quantity: Long) {
        assertThat(caller.refund(1L, quantity, "12000", requestKey = "key-1")).isEqualTo(CallerAnswer.Refused("C001"))
        assertThat(statusOf(quantity = quantity)).isEqualTo(Status.Code.INVALID_ARGUMENT)

        verifyNoInteractions(appliedRequestKeyGuard, productStatisticsCommandService)
    }

    @Test
    fun 요청_키가_없으면_더하지_않고_거절한다() {
        val withRealGuard = InventoryCommandTestServer(
            GrpcProductStatisticsCommandService(productStatisticsCommandService, AppliedRequestKeyGuard(mock(), mock()))
        )

        withRealGuard.use {
            assertThat(GrpcRefundStatisticsCaller(it).refund(1L, 3, "12000")).isEqualTo(CallerAnswer.Refused("IRK001"))
        }

        verifyNoInteractions(productStatisticsCommandService)
    }

    @Test
    fun 읽을_수_없는_금액과_없는_상품은_INVALID_ARGUMENT다() {
        assertThat(statusOf(amount = "만원")).isEqualTo(Status.Code.INVALID_ARGUMENT)

        doAnswer { throw IllegalArgumentException("상품을 찾을 수 없습니다: 1") }
            .whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())
        assertThat(statusOf()).isEqualTo(Status.Code.INVALID_ARGUMENT)
    }

    private fun statusOf(quantity: Long = 3, amount: String = "12000"): Status.Code {
        val request = applyRefundRequest {
            this.productId = 1L
            this.quantity = quantity
            this.amount = amount
            this.requestKey = "key-1"
        }
        return assertThrows<StatusRuntimeException> { caller.apply(request) }.status.code
    }
}
