package com.hoppingmall.payment.internal

import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentCommandServiceImpl
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.payment.service.PaymentNotificationService
import com.hoppingmall.payment.point.exception.PointInsufficientBalanceException
import com.hoppingmall.payment.point.service.PointCommandService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.sql.SQLIntegrityConstraintViolationException
import java.time.LocalDateTime

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class PaymentCommandEntryContract {

    protected val paymentRepository: PaymentRepository = mock {
        on { save(any<Payment>()) } doAnswer { it.arguments[0] as Payment }
    }
    protected val pointCommandService: PointCommandService = mock()
    private val couponCommandService: CouponCommandService = mock()
    private val paymentEventService: PaymentEventService = mock()
    private val paymentNotificationService: PaymentNotificationService = mock()

    protected val paymentCommandService: PaymentCommandService = PaymentCommandServiceImpl(
        paymentRepository,
        mock(),
        paymentEventService,
        paymentNotificationService,
        couponCommandService,
        PaymentMetrics(SimpleMeterRegistry()),
        mock(),
        mock(),
        mock(),
        pointCommandService
    )

    protected abstract val caller: PaymentCommandCaller

    enum class Interruption(val answer: CallerAnswer, val exception: () -> RuntimeException) {
        BUSINESS_REFUSAL(CallerAnswer.Refused("PNT001"), { PointInsufficientBalanceException() }),
        INVALID_STATE(CallerAnswer.Refused("C002"), { IllegalStateException("상태 오류") }),
        DUPLICATE_RESOURCE(
            CallerAnswer.Refused("C003"),
            { DataIntegrityViolationException("중복", SQLIntegrityConstraintViolationException("중복", "23000", 1062)) }
        ),
        LOCK_NOT_ACQUIRED(CallerAnswer.Failed, { CannotAcquireLockException("잠금 대기 시간 초과") }),
        UNEXPECTED(CallerAnswer.Failed, { RuntimeException("고장") })
    }

    @Test
    fun 결제가_끝난_주문이면_결제를_취소하고_쿠폰과_포인트를_되돌리고_취소를_한_번_알린다() {
        val payment = given(PaymentStatus.SUCCESS)

        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.Cancelled)

        assertThat(payment.status).isEqualTo(PaymentStatus.CANCELLED)
        assertCancelledOnce()
    }

    @Test
    fun 이미_취소된_결제도_취소됨으로_답하고_되돌리기와_알림을_되풀이하지_않는다() {
        given(PaymentStatus.SUCCESS)

        val answers = List(2) { caller.cancelByOrder(ORDER_ID) }

        assertThat(answers).containsOnly(CallerAnswer.Cancelled)
        assertCancelledOnce()
    }

    @Test
    fun 살아_있는_결제가_없는_주문은_결제_없음으로_답하고_아무것도_잠그지_않는다() {
        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.NoPayment)

        verify(paymentRepository).findByActiveOrderId(ORDER_ID)
        verify(paymentRepository, never()).findByIdForUpdate(any())
        assertNothingChanged()
    }

    @Test
    fun 진행_중인_결제는_취소하지_않고_PAY013으로_거절한다() {
        val payment = given(PaymentStatus.PENDING)

        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.Refused("PAY013"))

        assertThat(payment.status).isEqualTo(PaymentStatus.PENDING)
        assertNothingChanged()
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus::class, names = ["FAILED", "REFUNDED"])
    fun 찾을_때는_진행_중이거나_끝난_결제였어도_잠근_뒤에_취소할_수_없는_상태면_PAY006으로_거절한다(locked: PaymentStatus) {
        val payment = given(if (locked == PaymentStatus.FAILED) PaymentStatus.PENDING else PaymentStatus.SUCCESS, locked)

        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.Refused("PAY006"))

        assertThat(payment.status).isEqualTo(locked)
        assertNothingChanged()
    }

    @Test
    fun 찾을_때는_진행_중이던_결제가_잠근_뒤에_끝나_있으면_취소한다() {
        val payment = given(PaymentStatus.PENDING, PaymentStatus.SUCCESS)

        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.Cancelled)

        assertThat(payment.status).isEqualTo(PaymentStatus.CANCELLED)
        assertCancelledOnce()
    }

    @Test
    fun 찾은_결제가_잠그기_전에_사라지면_결제_없음으로_답한다() {
        val found = payment(PaymentStatus.SUCCESS)
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(found)

        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.NoPayment)

        verify(paymentRepository).findByIdForUpdate(PAYMENT_ID)
        assertNothingChanged()
    }

    @ParameterizedTest
    @EnumSource(Interruption::class)
    fun 취소하는_도중의_실패는_취소됨이나_결제_없음으로_읽히지_않는다(interruption: Interruption) {
        given(PaymentStatus.SUCCESS)
        doAnswer { throw interruption.exception() }
            .whenever(pointCommandService).restoreUsedPoints(any(), any(), any(), any(), any())

        assertThat(caller.cancelByOrder(ORDER_ID)).isEqualTo(interruption.answer)

        verifyNoInteractions(paymentEventService, paymentNotificationService)
    }

    protected fun given(found: PaymentStatus, locked: PaymentStatus = found): Payment {
        val foundPayment = payment(found)
        val lockedPayment = payment(locked)
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(foundPayment)
        whenever(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(lockedPayment)
        return lockedPayment
    }

    private fun payment(status: PaymentStatus): Payment {
        val payment = Payment.create(
            orderId = ORDER_ID,
            userId = USER_ID,
            amount = BigDecimal("27000"),
            method = PaymentMethod.CREDIT_CARD,
            pointAmount = BigDecimal("3000"),
            couponId = 5L
        )
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID)
        when (status) {
            PaymentStatus.PENDING -> Unit
            PaymentStatus.FAILED -> payment.updateStatus(PaymentStatus.FAILED, errorMessage = "카드 한도 초과")
            PaymentStatus.SUCCESS -> payment.succeed()
            PaymentStatus.CANCELLED, PaymentStatus.REFUNDED -> {
                payment.succeed()
                payment.updateStatus(status, payment.transactionId, payment.completedAt)
            }
        }
        return payment
    }

    private fun Payment.succeed() =
        updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-1", completedAt = LocalDateTime.now())

    private fun assertCancelledOnce() {
        verify(paymentRepository, times(1)).save(any<Payment>())
        verify(couponCommandService, times(1)).restoreCouponByOrder(ORDER_ID)
        verify(pointCommandService, times(1))
            .restoreUsedPoints(eq(USER_ID), eq(PAYMENT_ID), eq(ORDER_ID), eq("use-cancel-$PAYMENT_ID"), any())
        verify(paymentEventService, times(1)).publishPaymentCancelledEvent(any())
        verify(paymentEventService, times(1)).publishMembershipCancelRevertEvent(any())
        verify(paymentNotificationService, times(1)).publishPaymentCancelledNotification(any())
    }

    private fun assertNothingChanged() {
        verify(paymentRepository, never()).save(any<Payment>())
        verifyNoInteractions(couponCommandService, pointCommandService, paymentEventService, paymentNotificationService)
    }

    protected companion object {
        const val ORDER_ID = 7001L
        const val PAYMENT_ID = 100L
        const val USER_ID = 31L
    }
}
