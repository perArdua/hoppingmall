package com.hoppingmall.order.order.domain

import com.hoppingmall.order.order.enum.OrderCancelReason
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal

@DisplayName("주문 취소와 취소 이유")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderCancelTest {

    @Test
    fun 이유_없이는_취소_상태로_바꿀_수_없다() {
        val order = order()

        assertThatThrownBy { order.updateStatus(OrderStatus.CANCELLED) }.isInstanceOf(IllegalArgumentException::class.java)

        assertThat(order.status).isEqualTo(OrderStatus.CREATED)
    }

    @Test
    fun 이미_취소된_주문은_다시_취소할_수_없고_처음_이유가_남는다() {
        val order = order()
        order.cancel(OrderCancelReason.BUYER_BEFORE_PAYMENT)

        assertThatThrownBy { order.cancel(OrderCancelReason.UNKNOWN) }.isInstanceOf(OrderInvalidStatusException::class.java)

        assertThat(order.cancelReason).isEqualTo(OrderCancelReason.BUYER_BEFORE_PAYMENT)
    }

    @Test
    fun 결제_완료_주문은_취소_요청을_거치지_않으면_취소되지_않고_이유도_남지_않는다() {
        val order = order()
        listOf(OrderStatus.PAYING, OrderStatus.PAID).forEach(order::updateStatus)

        assertThatThrownBy { order.cancel(OrderCancelReason.STOCK_REFUSED) }.isInstanceOf(OrderInvalidStatusException::class.java)

        assertThat(order.status).isEqualTo(OrderStatus.PAID)
        assertThat(order.cancelReason).isNull()
    }

    @ParameterizedTest
    @EnumSource(OrderCancelReason::class)
    fun 모든_문구는_돈을_돌려준다고만_하고_이미_돌려줬거나_청구되지_않았다고_하지_않는다(reason: OrderCancelReason) {
        assertThat(reason.message).endsWith("돌려드립니다.")
        assertThat(reason.message).doesNotContain("돌려드렸", "환불되었", "환불이 완료", "환불했", "청구되지", "결제되지 않", "곧")
    }

    @ParameterizedTest
    @EnumSource(OrderCancelReason::class)
    fun 시스템이_취소한_결제_완료_주문의_문구만_고객이_취소한_것이_아니라고_한다(reason: OrderCancelReason) {
        val bySystemAfterPayment = reason in setOf(OrderCancelReason.STOCK_REFUSED, OrderCancelReason.STOCK_CONFIRM_TIMED_OUT)

        assertThat(reason.message.contains("고객님이 취소하신 것이 아니며")).isEqualTo(bySystemAfterPayment)
    }

    @ParameterizedTest
    @EnumSource(OrderCancelReason::class)
    fun 이유_이름은_열_길이를_넘지_않는다(reason: OrderCancelReason) {
        assertThat(reason.name.length).isLessThanOrEqualTo(32)
    }

    private fun order() = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
}
