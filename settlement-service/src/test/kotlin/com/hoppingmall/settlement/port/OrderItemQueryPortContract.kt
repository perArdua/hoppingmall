package com.hoppingmall.settlement.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime

abstract class OrderItemQueryPortContract : SettlementQueryPortContract("order-item-query") {

    protected abstract val port: OrderItemQueryPort

    protected abstract fun calleeAnswers(items: List<OrderItemInfo>)

    protected abstract fun questionsAsked(): List<PeriodQuestion>

    override fun ask(): List<OrderItemInfo> = port.findDeliveredItemsBySellerAndPeriod(SELLER_ID, START, END)

    @Test
    fun 배송_완료_항목이_있으면_모든_필드를_순서대로_그대로_돌려준다() {
        calleeAnswers(ITEMS)

        assertThat(ask()).isEqualTo(ITEMS)

        assertThat(questionsAsked()).containsExactly(PeriodQuestion(SELLER_ID, START, END))
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 배송_완료_항목이_하나도_없으면_빈_목록이고_서킷은_성공으로_센다() {
        calleeAnswers(emptyList())

        assertThat(ask()).isEmpty()

        assertThat(callee.timesAsked()).isEqualTo(1)
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 찾는_것이_없다는_답은_빈_목록이_아니라_요청_거절_예외이고_서킷은_세지_않는다() {
        callee.saysAbsent()

        repeat(5) { assertRejected() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertNotRecorded()
    }

    companion object {
        const val SELLER_ID = 3L
        val START = LocalDateTime.of(2026, 1, 1, 0, 0)
        val END = LocalDateTime.of(2026, 2, 1, 9, 30, 15, 123_456_000)
        val ITEMS = listOf(
            OrderItemInfo(11L, 21L, SELLER_ID, 31L, "겨울 외투", BigDecimal("12000.50"), 2, BigDecimal("24001.00")),
            OrderItemInfo(12L, 22L, SELLER_ID, 32L, "장갑", BigDecimal("900.00"), 1, BigDecimal("900.00"))
        )
    }
}
