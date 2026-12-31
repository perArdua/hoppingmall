package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.order.grpc.CloseOrderResponse.OutcomeCase
import com.hoppingmall.order.internal.InternalOrderCloseService
import com.hoppingmall.order.internal.InternalOrderCloseService.OrderClosing
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.refund.exception.RefundException
import com.hoppingmall.order.refund.exception.RefundNotCompletedException
import com.hoppingmall.order.refund.exception.code.RefundErrorCode
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@DisplayName("gRPC로 받는 주문 닫기")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcOrderCommandServiceTest {

    private val internalOrderCloseService: InternalOrderCloseService = mock()
    private val server = OrderCommandServer(internalOrderCloseService)

    enum class Rejection(val outcome: OutcomeCase, val reason: String, val close: () -> OrderClosing) {
        NO_ORDER(OutcomeCase.NO_ORDER, "no_order", { OrderClosing.NO_ORDER }),
        REFUND_INCOMPLETE(OutcomeCase.REFUND_INCOMPLETE, "refund_incomplete", { throw RefundNotCompletedException() }),
        NOT_CLOSABLE(OutcomeCase.NOT_CLOSABLE, "not_closable", { throw OrderInvalidStatusException(OrderStatus.CANCEL_FAILED) })
    }

    enum class OtherRefusal(val status: Status.Code, val code: String, val exception: () -> RuntimeException) {
        ORDER_NOT_FOUND(Status.Code.NOT_FOUND, "ORD001", { OrderNotFoundException() }),
        OTHER_REFUND_CONFLICT(
            Status.Code.FAILED_PRECONDITION, "RFD022", { RefundException(RefundErrorCode.REFUND_ORDER_CANCELLED) }
        )
    }

    @AfterEach
    fun tearDown() = server.close()

    @ParameterizedTest
    @CsvSource("CLOSED, false", "ALREADY_CLOSED, true")
    fun 닫힘은_이미_닫혀_있었는지를_함께_답하고_거절로_세지_않는다(closing: OrderClosing, already: Boolean) {
        whenever(internalOrderCloseService.close(ORDER_ID)).thenReturn(closing)

        val answer = server.close(ORDER_ID)

        assertThat(answer.outcomeCase).isEqualTo(OutcomeCase.CLOSED)
        assertThat(answer.closed.already).isEqualTo(already)
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @Test
    fun 거절_종류마다의_지표가_처음부터_0으로_있다() {
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @ParameterizedTest
    @EnumSource(Rejection::class)
    fun 거절은_상태_OK의_값으로_답하고_그_종류만_한_번_센다(rejection: Rejection) {
        whenever(internalOrderCloseService.close(ORDER_ID)).thenAnswer { rejection.close() }

        assertThat(server.close(ORDER_ID).outcomeCase).isEqualTo(rejection.outcome)

        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED + (rejection.reason to 1.0))
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun 주문_번호가_빠지거나_음수면_주문_없음이_아니라_잘못된_요청으로_거절한다(orderId: Long) {
        val refused = assertThrows<StatusRuntimeException> { server.close(orderId) }

        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("C001")
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
        verifyNoInteractions(internalOrderCloseService)
    }

    @ParameterizedTest
    @EnumSource(OtherRefusal::class)
    fun 닫기의_결과가_아닌_업무_예외는_결과_값도_UNKNOWN도_아니라_코드가_있는_오류_상태다(refusal: OtherRefusal) {
        whenever(internalOrderCloseService.close(ORDER_ID)).thenAnswer { throw refusal.exception() }

        val refused = assertThrows<StatusRuntimeException> { server.close(ORDER_ID) }

        assertThat(refused.status.code).isEqualTo(refusal.status)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo(refusal.code)
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
    }

    private companion object {
        const val ORDER_ID = 7001L
        val NOTHING_REJECTED = mapOf("no_order" to 0.0, "refund_incomplete" to 0.0, "not_closable" to 0.0)
    }
}
