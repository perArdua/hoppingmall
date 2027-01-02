package com.hoppingmall.payment.internal

import com.hoppingmall.payment.grpc.PaymentCommandServer
import com.hoppingmall.payment.payment.enum.PaymentStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("gRPC로 받는 주문별 결제 취소가 지키는 약속")
class GrpcPaymentCommandEntryContractTest : PaymentCommandEntryContract() {

    private val server = PaymentCommandServer(paymentCommandService)

    override val caller = GrpcPaymentCommandCaller(server)

    @AfterEach
    fun stopServer() = server.close()

    @Test
    fun 처음_취소와_이미_취소된_결제를_already로_구별해_답한다() {
        given(PaymentStatus.SUCCESS)

        val answers = List(2) { server.cancelByOrder(ORDER_ID) }

        assertThat(answers.map { it.cancelled.already }).containsExactly(false, true)
    }

    @Test
    fun 취소할_수_없으면_찾을_때가_아니라_잠근_뒤의_상태를_알린다() {
        given(PaymentStatus.PENDING, PaymentStatus.FAILED)
        assertThat(server.cancelByOrder(ORDER_ID).notCancellable.status).isEqualTo("FAILED")

        given(PaymentStatus.SUCCESS, PaymentStatus.REFUNDED)
        assertThat(server.cancelByOrder(ORDER_ID).notCancellable.status).isEqualTo("REFUNDED")
    }
}
