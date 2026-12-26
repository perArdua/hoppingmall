package com.hoppingmall.settlement.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigDecimal
import java.time.LocalDateTime

abstract class OrderItemQueryPortContract : SettlementQueryPortContract("order-item-query") {

    protected abstract val port: OrderItemQueryPort

    protected abstract fun calleeAnswers(items: List<OrderItemInfo>)

    protected abstract fun calleeAnswersWithAmountsInSecondItem(productPrice: String?, totalPrice: String?)

    protected abstract fun questionsAsked(): List<PeriodQuestion>

    override fun ask(): List<OrderItemInfo> = port.findDeliveredItemsBySellerAndPeriod(SELLER_ID, START, END)

    override fun calleeAnswersAnything() = calleeAnswers(ITEMS)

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
        callee.answersAbsent()

        repeat(5) { assertRejected() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertNotRecorded()
    }

    @ParameterizedTest
    @CsvSource(value = ["null, 900.00", "abc, 900.00", "900.00, null", "900.00, abc"], nullValues = ["null"])
    fun 금액이_빠졌거나_숫자가_아닌_항목이_하나라도_있으면_0원이나_남은_목록이_아니라_통신_오류_예외이고_서킷이_실패로_센다(
        productPrice: String?,
        totalPrice: String?
    ) {
        calleeAnswersWithAmountsInSecondItem(productPrice, totalPrice)

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 아주_큰_목록도_잘리지_않고_모든_항목이_온다() {
        val items = (1L..LARGE_LIST_SIZE).map {
            OrderItemInfo(
                LARGE_ID + it, LARGE_ID + it, SELLER_ID, LARGE_ID + it, LONG_PRODUCT_NAME, BigDecimal("12000.50"), 2, BigDecimal("24001.00")
            )
        }
        calleeAnswers(items)

        val answer = ask()

        assertThat(answer.size).isEqualTo(LARGE_LIST_SIZE)
        assertThat(answer.sumOf { it.totalPrice }).isEqualByComparingTo(BigDecimal("24001.00") * BigDecimal(LARGE_LIST_SIZE))
        assertThat(answer.sumOf { it.id }).isEqualTo(items.sumOf { it.id })
        assertRecordedAsSuccess(1)
    }

    companion object {
        private const val LARGE_LIST_SIZE = 45_000
        private const val LARGE_ID = 1_000_000_000_000L
        private val LONG_PRODUCT_NAME = "가".repeat(25)
        const val SELLER_ID = 3L
        val START = LocalDateTime.of(2026, 1, 1, 0, 0)
        val END = LocalDateTime.of(2026, 2, 1, 9, 30, 15, 123_456_000)
        val ITEMS = listOf(
            OrderItemInfo(11L, 21L, SELLER_ID, 31L, "겨울 외투", BigDecimal("12000.50"), 2, BigDecimal("24001.00")),
            OrderItemInfo(12L, 22L, SELLER_ID, 32L, "장갑", BigDecimal("900.00"), 1, BigDecimal("900.00"))
        )
    }
}
