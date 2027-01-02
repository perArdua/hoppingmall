package com.hoppingmall.payment.internal

import com.hoppingmall.payment.payment.enum.PaymentStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever

@DisplayName("HTTP로 받는 주문별 결제 취소가 지키는 약속")
class HttpPaymentCommandEntryContractTest : PaymentCommandEntryContract() {

    override val caller = HttpPaymentCommandCaller(paymentRepository, paymentCommandService)

    @Test
    fun 살아_있는_결제가_없으면_코드도_본문도_없는_404다() {
        val response = caller.send(ORDER_ID)

        assertThat(response.status).isEqualTo(404)
        assertThat(response.contentAsString).isEmpty()
    }

    @Test
    fun 찾은_결제가_잠그기_전에_사라지면_PAY001이_담긴_404다() {
        given(PaymentStatus.SUCCESS)
        whenever(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(null)

        val response = caller.send(ORDER_ID)

        assertThat(response.status).isEqualTo(404)
        assertThat(response.contentAsString).contains("PAY001")
    }

    @Test
    fun 거절마다_주문_쪽_어댑터가_갈라_보는_상태로_답한다() {
        given(PaymentStatus.PENDING)
        assertThat(caller.send(ORDER_ID).status).isEqualTo(409)

        given(PaymentStatus.PENDING, PaymentStatus.FAILED)
        assertThat(caller.send(ORDER_ID).status).isEqualTo(400)
    }
}
