package com.hoppingmall.product.internal

import com.hoppingmall.product.internal.enums.AppliedRequestOperation
import com.hoppingmall.product.internal.exception.InvalidRequestKeyException
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.dao.DataIntegrityViolationException
import java.math.BigDecimal
import java.sql.SQLIntegrityConstraintViolationException

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class RefundStatisticsEntryContract {

    protected val productStatisticsCommandService: ProductStatisticsCommandService = mock()
    protected val appliedRequestKeyGuard: AppliedRequestKeyGuard = mock()

    protected abstract val caller: RefundStatisticsCaller

    enum class Refusal(val code: String, val exception: () -> RuntimeException) {
        MALFORMED_REQUEST_KEY("IRK001", { InvalidRequestKeyException() }),
        PRODUCT_NOT_FOUND("C001", { IllegalArgumentException("상품을 찾을 수 없습니다: 1") }),
        INVALID_STATE("C002", { IllegalStateException("상태 오류") }),
        DUPLICATE_RESOURCE("C003", { DataIntegrityViolationException("중복", SQLIntegrityConstraintViolationException("중복", "23000", 1062)) })
    }

    @Test
    fun 정가가_오면_정가에_수량을_곱한_금액을_요청_키로_한_번만_더한다() {
        applyRequests()

        assertThat(caller.refund(1L, 3, "12000", productPrice = "5000", requestKey = "key-1")).isEqualTo(CallerAnswer.Done)

        verify(appliedRequestKeyGuard).applyOnce(eq(AppliedRequestOperation.REFUND_STATISTICS), eq("key-1"), any())
        verify(productStatisticsCommandService).incrementRefundStats(1L, 3, BigDecimal("15000"))
    }

    @Test
    fun 정가가_없으면_환불_금액을_더한다() {
        applyRequests()

        assertThat(caller.refund(1L, 3, "12000", productPrice = null, requestKey = "key-1")).isEqualTo(CallerAnswer.Done)

        verify(productStatisticsCommandService).incrementRefundStats(1L, 3, BigDecimal("12000"))
    }

    @Test
    fun 정가_0은_정가가_없는_것이_아니라_0원이다() {
        applyRequests()

        caller.refund(1L, 3, "12000", productPrice = "0", requestKey = "key-1")

        verify(productStatisticsCommandService).incrementRefundStats(1L, 3, BigDecimal("0"))
    }

    @Test
    fun 소수점_아래_금액이_그대로_전해진다() {
        applyRequests()

        caller.refund(1L, 1, "1999.99", requestKey = "key-1")
        caller.refund(1L, 3, "0", productPrice = "0.10", requestKey = "key-2")

        verify(productStatisticsCommandService).incrementRefundStats(1L, 1, BigDecimal("1999.99"))
        verify(productStatisticsCommandService).incrementRefundStats(1L, 3, BigDecimal("0.30"))
    }

    @Test
    fun 이미_적용한_요청_키면_더하지_않고_같은_답을_한다() {
        assertThat(caller.refund(1L, 3, "12000", requestKey = "key-1")).isEqualTo(CallerAnswer.Done)

        verify(appliedRequestKeyGuard).applyOnce(eq(AppliedRequestOperation.REFUND_STATISTICS), eq("key-1"), any())
        verifyNoInteractions(productStatisticsCommandService)
    }

    @Test
    fun 수량이나_금액이_빠지면_더하지_않고_거절한다() {
        assertThat(caller.refund(1L, null, "12000", requestKey = "key-1")).isEqualTo(INVALID_INPUT)
        assertThat(caller.refund(1L, 3, null, requestKey = "key-1")).isEqualTo(INVALID_INPUT)
        assertThat(caller.refund(1L, 3, null, productPrice = "5000", requestKey = "key-1")).isEqualTo(INVALID_INPUT)

        verifyNoInteractions(appliedRequestKeyGuard, productStatisticsCommandService)
    }

    @ParameterizedTest
    @ValueSource(strings = ["만원", "12,000", "1.2.3"])
    fun 읽을_수_없는_금액과_정가는_0으로_보지_않고_거절한다(unreadable: String) {
        assertThat(caller.refund(1L, 3, unreadable, requestKey = "key-1")).isEqualTo(INVALID_INPUT)
        assertThat(caller.refund(1L, 3, "12000", productPrice = unreadable, requestKey = "key-1")).isEqualTo(INVALID_INPUT)

        verifyNoInteractions(appliedRequestKeyGuard, productStatisticsCommandService)
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 거절한_이유의_코드를_그대로_돌려준다(refusal: Refusal) {
        doAnswer { throw refusal.exception() }.whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())

        assertThat(caller.refund(1L, 3, "12000", requestKey = "key-1")).isEqualTo(CallerAnswer.Refused(refusal.code))
    }

    @Test
    fun 예상하지_못한_오류는_거절이_아니라_실패다() {
        doAnswer { throw RuntimeException("고장") }.whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())

        assertThat(caller.refund(1L, 3, "12000", requestKey = "key-1")).isEqualTo(CallerAnswer.Failed)
    }

    private fun applyRequests() {
        doAnswer { it.getArgument<() -> Unit>(2).invoke() }.whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())
    }

    private companion object {
        val INVALID_INPUT = CallerAnswer.Refused("C001")
    }
}
