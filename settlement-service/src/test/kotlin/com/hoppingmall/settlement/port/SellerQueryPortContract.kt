package com.hoppingmall.settlement.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

abstract class SellerQueryPortContract : SettlementQueryPortContract("seller-query") {

    protected abstract val port: SellerQueryPort

    protected abstract fun calleeAnswers(sellerId: Long, userId: Long, approvalStatus: String)

    protected abstract fun userIdsAsked(): List<Long>

    override fun ask(): SellerInfo? = port.findByUserId(USER_ID)

    override fun calleeAnswersAnything() = calleeAnswers(SELLER_ID, USER_ID, "APPROVED")

    @ParameterizedTest
    @CsvSource("APPROVED, true", "PENDING, false", "REJECTED, false", "approved, false")
    fun 판매자가_있으면_판매자_id와_사용자_id를_돌려주고_APPROVED일_때만_승인으로_본다(approvalStatus: String, approved: Boolean) {
        calleeAnswers(SELLER_ID, USER_ID, approvalStatus)

        assertThat(ask()).isEqualTo(SellerInfo(id = SELLER_ID, userId = USER_ID, approved = approved))

        assertThat(userIdsAsked()).containsExactly(USER_ID)
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 없는_판매자면_null이고_서킷은_성공으로_센다() {
        callee.answersAbsent()

        repeat(5) { assertThat(ask()).isNull() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertRecordedAsSuccess(5)
    }

    companion object {
        const val SELLER_ID = 5L
        const val USER_ID = 10L
    }
}
