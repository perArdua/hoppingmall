package com.hoppingmall.payment.payment.service

import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.LocalDateTime

@DisplayName("오래된 진행 중 결제를 닫는 예약 작업")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StalePendingPaymentSchedulerTest {

    private val paymentRepository: PaymentRepository = mock()
    private val paymentCommandService: PaymentCommandService = mock()

    @Test
    fun 만든_지_5분이_지난_진행_중_결제만_찾는다() {
        val before = LocalDateTime.now().minusMinutes(5)

        scheduler().closeStalePendingPayments()

        val createdBefore = argumentCaptor<LocalDateTime>()
        verify(paymentRepository).findIdsByStatusCreatedBefore(eq(PaymentStatus.PENDING), createdBefore.capture(), eq(0L), any())
        assertThat(createdBefore.firstValue).isBetween(before, LocalDateTime.now().minusMinutes(5))
    }

    @Test
    fun 한_건을_닫지_못해도_나머지와_다음_묶음을_계속_닫는다() {
        whenever(paymentRepository.findIdsByStatusCreatedBefore(any(), any(), eq(0L), any())).thenReturn(listOf(1L, 2L))
        whenever(paymentRepository.findIdsByStatusCreatedBefore(any(), any(), eq(2L), any())).thenReturn(listOf(3L))
        whenever(paymentCommandService.closePendingPayment(1L)).thenThrow(IllegalStateException("결제사 장애"))

        scheduler().closeStalePendingPayments()

        verify(paymentCommandService).closePendingPayment(1L)
        verify(paymentCommandService).closePendingPayment(2L)
        verify(paymentCommandService).closePendingPayment(3L)
    }

    @Test
    fun 기준_시간이_결제_요청이_끝나기까지_걸릴_수_있는_시간보다_길지_않으면_만들_때_실패한다() {
        assertThatThrownBy { scheduler(StalePendingPaymentScheduler.LONGEST_PAYMENT_REQUEST_MS) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun scheduler(staleAgeMs: Long = 300_000L) =
        StalePendingPaymentScheduler(paymentRepository, paymentCommandService, staleAgeMs)
}
