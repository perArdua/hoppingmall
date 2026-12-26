package com.hoppingmall.settlement.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime

abstract class RefundQueryPortContract : SettlementQueryPortContract("refund-query") {

    protected abstract val port: RefundQueryPort

    protected abstract fun calleeAnswers(refunds: List<RefundInfo>)

    protected abstract fun questionsAsked(): List<PeriodQuestion>

    override fun ask(): List<RefundInfo> = port.findCompletedBySellerAndPeriod(SELLER_ID, START, END)

    @Test
    fun 완료된_환불이_있으면_환불_id와_금액을_순서대로_그대로_돌려준다() {
        calleeAnswers(REFUNDS)

        assertThat(ask()).isEqualTo(REFUNDS)

        assertThat(questionsAsked()).containsExactly(PeriodQuestion(SELLER_ID, START, END))
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 완료된_환불이_하나도_없으면_빈_목록이고_서킷은_성공으로_센다() {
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
        val REFUNDS = listOf(RefundInfo(41L, BigDecimal("5000.50")), RefundInfo(42L, BigDecimal("700.00")))
    }
}
