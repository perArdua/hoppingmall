package com.hoppingmall.settlement.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.LocalDateTime

abstract class RefundQueryPortContract : SettlementQueryPortContract("refund-query") {

    protected abstract val port: RefundQueryPort

    protected abstract fun calleeAnswers(refunds: List<RefundInfo>)

    protected abstract fun calleeAnswersWithAmountInSecondRefund(refundAmount: String?)

    protected abstract fun calleeAnswersWithReturnShippingFeeInSecondRefund(returnShippingFee: String?)

    protected abstract fun questionsAsked(): List<PeriodQuestion>

    override fun ask(): List<RefundInfo> = port.findCompletedBySellerAndPeriod(SELLER_ID, START, END)

    override fun calleeAnswersAnything() = calleeAnswers(REFUNDS)

    @Test
    fun 완료된_환불이_있으면_환불_id와_상품_금액과_반품_배송비를_순서대로_돌려준다() {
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
        callee.answersAbsent()

        repeat(5) { assertRejected() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertNotRecorded()
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["abc"])
    fun 금액이_빠졌거나_숫자가_아닌_환불이_하나라도_있으면_0원이나_남은_목록이_아니라_통신_오류_예외이고_서킷이_실패로_센다(refundAmount: String?) {
        calleeAnswersWithAmountInSecondRefund(refundAmount)

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["abc"])
    fun 반품_배송비가_빠졌거나_숫자가_아니면_0원으로_보지_않고_통신_오류_예외이고_서킷이_실패로_센다(returnShippingFee: String?) {
        calleeAnswersWithReturnShippingFeeInSecondRefund(returnShippingFee)

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 아주_큰_목록도_잘리지_않고_모든_환불이_온다() {
        val refunds = (1L..LARGE_LIST_SIZE).map { RefundInfo(LARGE_ID + it, BigDecimal("1234567890.12")) }
        calleeAnswers(refunds)

        val answer = ask()

        assertThat(answer.size).isEqualTo(LARGE_LIST_SIZE)
        assertThat(answer.sumOf { it.refundAmount }).isEqualByComparingTo(BigDecimal("1234567890.12") * BigDecimal(LARGE_LIST_SIZE))
        assertThat(answer.sumOf { it.id }).isEqualTo(refunds.sumOf { it.id })
        assertRecordedAsSuccess(1)
    }

    companion object {
        private const val LARGE_LIST_SIZE = 240_000
        private const val LARGE_ID = 1_000_000_000_000L
        const val SELLER_ID = 3L
        val START = LocalDateTime.of(2026, 1, 1, 0, 0)
        val END = LocalDateTime.of(2026, 2, 1, 9, 30, 15, 123_456_000)
        val REFUNDS = listOf(
            RefundInfo(41L, BigDecimal("5000.50"), BigDecimal("3000.25")),
            RefundInfo(42L, BigDecimal("700.00"), BigDecimal("0.00"))
        )
    }
}
