package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.PaymentReturnMetrics
import com.hoppingmall.order.order.domain.PaymentReturn
import com.hoppingmall.order.order.domain.repository.PaymentReturnRepository
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentCommandPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Duration
import java.time.LocalDateTime

@ExtendWith(MockitoExtension::class)
@DisplayName("취소된 주문의 결제 취소를 다시 요청하는 스케줄러")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentReturnSchedulerTest {

    @Mock
    private lateinit var paymentReturnRepository: PaymentReturnRepository

    @Mock
    private lateinit var paymentCommandPort: PaymentCommandPort

    @Mock
    private lateinit var paymentReturnMetrics: PaymentReturnMetrics

    @Test
    fun 다른_인스턴스가_먼저_맡은_행은_요청하지_않고_다음_행으로_넘어간다() {
        givenDue(paymentReturn(1L, FIRST_ORDER_ID), paymentReturn(2L, SECOND_ORDER_ID))
        whenever(paymentReturnRepository.claim(eq(1L), any(), any())).thenReturn(0)
        whenever(paymentReturnRepository.claim(eq(2L), any(), any())).thenReturn(1)
        whenever(paymentCommandPort.cancelPayment(SECOND_ORDER_ID)).thenReturn(PaymentCancellationResult.CANCELLED)

        scheduler().deliverDue()

        verify(paymentCommandPort, never()).cancelPayment(FIRST_ORDER_ID)
        verify(paymentReturnRepository).complete(eq(SECOND_ORDER_ID), any())
    }

    @ParameterizedTest
    @EnumSource(PaymentCancellationResult::class, names = ["CANCELLED", "NOT_FOUND"])
    fun 결제가_취소됐거나_돌려줄_결제가_없으면_행을_끝낸다(result: PaymentCancellationResult) {
        givenDue(paymentReturn(1L, FIRST_ORDER_ID))
        whenever(paymentReturnRepository.claim(any(), any(), any())).thenReturn(1)
        whenever(paymentCommandPort.cancelPayment(FIRST_ORDER_ID)).thenReturn(result)

        scheduler().deliverDue()

        verify(paymentReturnRepository).complete(eq(FIRST_ORDER_ID), any())
    }

    @Test
    fun 결제_취소가_실패하면_행을_남겨_두고_다음_행으로_넘어간다() {
        givenDue(paymentReturn(1L, FIRST_ORDER_ID), paymentReturn(2L, SECOND_ORDER_ID))
        whenever(paymentReturnRepository.claim(any(), any(), any())).thenReturn(1)
        whenever(paymentCommandPort.cancelPayment(FIRST_ORDER_ID)).thenReturn(PaymentCancellationResult.FAILED)
        whenever(paymentCommandPort.cancelPayment(SECOND_ORDER_ID)).thenReturn(PaymentCancellationResult.CANCELLED)

        scheduler().deliverDue()

        verify(paymentReturnRepository, never()).complete(eq(FIRST_ORDER_ID), any())
        verify(paymentReturnRepository).complete(eq(SECOND_ORDER_ID), any())
    }

    @ParameterizedTest
    @CsvSource("0, 30", "1, 60", "2, 120", "3, 240", "4, 300", "6400, 300")
    fun 실패할수록_다음_요청을_늦추되_5분을_넘기지_않는다(attempts: Int, delaySeconds: Long) {
        givenDue(paymentReturn(1L, FIRST_ORDER_ID, attempts))
        whenever(paymentReturnRepository.claim(any(), any(), any())).thenReturn(1)
        whenever(paymentCommandPort.cancelPayment(FIRST_ORDER_ID)).thenReturn(PaymentCancellationResult.FAILED)

        scheduler().deliverDue()

        val nextAttemptAt = argumentCaptor<LocalDateTime>()
        verify(paymentReturnRepository).claim(eq(1L), eq(attempts), nextAttemptAt.capture())
        assertThat(Duration.between(LocalDateTime.now(), nextAttemptAt.firstValue).toMillis())
            .isBetween(delaySeconds * 1000 - 5_000, delaySeconds * 1000)
    }

    @Test
    fun 한_바퀴를_돌_때마다_남은_행_수와_가장_오래된_행의_시각을_지표로_넘긴다() {
        val oldest = paymentReturn(1L, FIRST_ORDER_ID)
        givenDue()
        whenever(paymentReturnRepository.countByStatus(PaymentReturn.PENDING)).thenReturn(3L)
        whenever(paymentReturnRepository.findFirstByStatusOrderByCreatedAtAsc(PaymentReturn.PENDING)).thenReturn(oldest)

        scheduler().run()

        verify(paymentReturnMetrics).update(3L, oldest.createdAt)
    }

    private fun givenDue(vararg due: PaymentReturn) {
        whenever(paymentReturnRepository.findDue(any(), any())).thenReturn(due.toList())
    }

    private fun scheduler() = PaymentReturnScheduler(
        paymentReturnRepository, paymentCommandPort, paymentReturnMetrics,
        batchSize = 20, retryBaseMs = 30_000, retryMaxMs = 300_000, warnAfterAttempts = 5,
        retentionDays = 30, cleanupBatchSize = 1000
    )

    private fun paymentReturn(returnId: Long, orderId: Long, attempts: Int = 0): PaymentReturn =
        PaymentReturn(
            orderId = orderId,
            status = PaymentReturn.PENDING,
            attempts = attempts,
            nextAttemptAt = LocalDateTime.now(),
            createdAt = LocalDateTime.now()
        ).apply { id = returnId }

    companion object {
        private const val FIRST_ORDER_ID = 11L
        private const val SECOND_ORDER_ID = 12L
    }
}
