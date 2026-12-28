package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.payment.coupon.exception.CouponNotFoundException
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse.OutcomeCase
import com.hoppingmall.payment.payment.dto.PaymentCancellation
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.exception.PaymentCancelInProgressException
import com.hoppingmall.payment.payment.exception.PaymentInvalidStateException
import com.hoppingmall.payment.payment.exception.PaymentNotFoundException
import com.hoppingmall.payment.payment.service.PaymentCommandService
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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@DisplayName("gRPC로 받는 주문별 결제 취소")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcPaymentCommandServiceTest {

    private val paymentCommandService: PaymentCommandService = mock()
    private val server = PaymentCommandServer(paymentCommandService)

    enum class Rejection(val outcome: OutcomeCase, val reason: String, val exception: () -> RuntimeException) {
        GONE_BEFORE_LOCK(OutcomeCase.NO_PAYMENT, "no_payment", { PaymentNotFoundException() }),
        PENDING(OutcomeCase.PENDING, "pending", { PaymentCancelInProgressException() }),
        NOT_CANCELLABLE(OutcomeCase.NOT_CANCELLABLE, "not_cancellable", { PaymentInvalidStateException(PaymentStatus.REFUNDED) })
    }

    @AfterEach
    fun tearDown() = server.close()

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun 취소됨은_이미_취소돼_있었는지를_함께_답하고_거절로_세지_않는다(alreadyCancelled: Boolean) {
        val cancellation = PaymentCancellation(mock(), alreadyCancelled)
        whenever(paymentCommandService.findPaymentIdByOrderId(ORDER_ID)).thenReturn(PAYMENT_ID)
        whenever(paymentCommandService.cancelOrConfirmCancelled(PAYMENT_ID)).thenReturn(cancellation)

        val answer = server.cancelByOrder(ORDER_ID)

        assertThat(answer.outcomeCase).isEqualTo(OutcomeCase.CANCELLED)
        assertThat(answer.cancelled.already).isEqualTo(alreadyCancelled)
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @Test
    fun 거절_종류마다의_지표가_처음부터_0으로_있다() {
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @Test
    fun 살아_있는_결제가_없으면_취소를_시작하지_않고_결제_없음으로_답하며_한_번_센다() {
        whenever(paymentCommandService.findPaymentIdByOrderId(ORDER_ID)).thenReturn(null)

        assertThat(server.cancelByOrder(ORDER_ID).outcomeCase).isEqualTo(OutcomeCase.NO_PAYMENT)

        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED + ("no_payment" to 1.0))
        verify(paymentCommandService, never()).cancelOrConfirmCancelled(any())
    }

    @ParameterizedTest
    @EnumSource(Rejection::class)
    fun 거절은_상태_OK의_값으로_답하고_그_종류만_한_번_센다(rejection: Rejection) {
        cancelThrows(rejection.exception)

        assertThat(server.cancelByOrder(ORDER_ID).outcomeCase).isEqualTo(rejection.outcome)

        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED + (rejection.reason to 1.0))
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1])
    fun 주문_번호가_빠지거나_음수면_결제_없음이_아니라_잘못된_요청으로_거절한다(orderId: Long) {
        val refused = assertThrows<StatusRuntimeException> { server.cancelByOrder(orderId) }

        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("C001")
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
        verifyNoInteractions(paymentCommandService)
    }

    @Test
    fun 결제가_아닌_다른_대상이_없다는_예외는_결제_없음이_아니라_코드가_있는_오류_상태다() {
        cancelThrows { CouponNotFoundException() }

        val refused = assertThrows<StatusRuntimeException> { server.cancelByOrder(ORDER_ID) }

        assertThat(refused.status.code).isEqualTo(Status.Code.NOT_FOUND)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("CPN001")
        assertThat(server.rejected()).isEqualTo(NOTHING_REJECTED)
    }

    private fun cancelThrows(exception: () -> RuntimeException) {
        whenever(paymentCommandService.findPaymentIdByOrderId(ORDER_ID)).thenReturn(PAYMENT_ID)
        whenever(paymentCommandService.cancelOrConfirmCancelled(PAYMENT_ID)).thenAnswer { throw exception() }
    }

    private companion object {
        const val ORDER_ID = 7001L
        const val PAYMENT_ID = 100L
        val NOTHING_REJECTED = mapOf("no_payment" to 0.0, "pending" to 0.0, "not_cancellable" to 0.0)
    }
}
