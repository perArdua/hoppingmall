package com.hoppingmall.order.internal

import com.hoppingmall.order.order.enum.OrderStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock

@DisplayName("HTTP로 받는 주문 닫기가 지키는 약속")
class HttpOrderCommandEntryContractTest : OrderCommandEntryContract() {

    override val caller = HttpOrderCommandCaller(
        InternalOrderController(InternalOrderCloseService(orderRepository, refundRepository), mock())
    )

    @Test
    fun 닫으면_본문이_없는_200이다() {
        given(OrderStatus.PAYING)

        val response = caller.send(ORDER_ID)

        assertThat(response.status).isEqualTo(200)
        assertThat(response.contentAsString).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(longs = [ORDER_ID + 1, 0, -1])
    fun 모르는_주문은_번호가_0이거나_음수여도_코드도_본문도_없는_404다(orderId: Long) {
        given(OrderStatus.PAYING)

        val response = caller.send(orderId)

        assertThat(response.status).isEqualTo(404)
        assertThat(response.contentAsString).isEmpty()
    }

    @Test
    fun 거절마다_결제_쪽이_갈라_보는_상태로_답한다() {
        given(OrderStatus.PAID)
        assertThat(caller.send(ORDER_ID).status).isEqualTo(409)

        given(OrderStatus.CANCEL_FAILED)
        assertThat(caller.send(ORDER_ID).status).isEqualTo(400)

        assertThat(caller.send(ORDER_ID, trusted = false).status).isEqualTo(401)
    }
}
