package com.hoppingmall.payment.payment.service

import com.hoppingmall.common.BaseEntity
import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.dto.PaymentResult
import com.hoppingmall.payment.payment.dto.request.PaymentRequest
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.point.service.strategy.PointEarnRateStrategy
import com.hoppingmall.payment.support.FakeOrderSummaryQueryPort
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.math.BigDecimal
import java.util.Optional

@DisplayName("결제사를 기다리는 동안 닫힌 결제에 늦게 온 결과")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentLateResultTest {

    private val paymentRepository: PaymentRepository = mock()
    private val paymentService: PaymentService = mock()
    private val paymentEventService: PaymentEventService = mock()
    private val paymentNotificationService: PaymentNotificationService = mock()
    private val couponCommandService: CouponCommandService = mock()
    private val pointCommandService: PointCommandService = mock()
    private val pointEarnRateStrategy: PointEarnRateStrategy = mock()
    private val transactionManager: PlatformTransactionManager = mock()
    private val orderSummaryQueryPort = FakeOrderSummaryQueryPort()

    private val service = PaymentCommandServiceImpl(
        paymentRepository,
        paymentService,
        paymentEventService,
        paymentNotificationService,
        couponCommandService,
        PaymentMetrics(SimpleMeterRegistry()),
        pointEarnRateStrategy,
        orderSummaryQueryPort,
        transactionManager,
        pointCommandService
    )

    @BeforeEach
    fun setUp() {
        orderSummaryQueryPort.put(ORDER_ID, BUYER_ID, ORDER_TOTAL)
        whenever(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
        whenever(pointEarnRateStrategy.getEarnRate(any())).thenReturn(BigDecimal("0.01"))
        whenever(paymentRepository.save(any<Payment>())).thenAnswer { (it.arguments[0] as Payment).withId() }
        whenever(paymentService.processPayment(any())).thenAnswer {
            PaymentResult.success(it.arguments[0] as Payment, TRANSACTION_ID)
        }
    }

    @Test
    fun 실패로_닫힌_뒤_늦게_온_성공은_결제를_성공으로_덮지_않고_완료_이벤트도_내지_않는다() {
        givenStored(storedPayment(ORDER_TOTAL) { it.updateStatus(PaymentStatus.FAILED, errorMessage = CLOSED_REASON) })

        val response = service.processPayment(request(), BUYER_ID)

        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
        verifyNoInteractions(paymentEventService, paymentNotificationService, couponCommandService, pointCommandService)
    }

    @Test
    fun 실패로_닫힌_뒤_성공이_늦게_오면_받은_돈을_결제사에서_한_번_취소한다() {
        val stored = storedPayment(ORDER_TOTAL) { it.updateStatus(PaymentStatus.FAILED, errorMessage = CLOSED_REASON) }
        givenStored(stored)

        service.processPayment(request(), BUYER_ID)

        verify(paymentService, times(1)).cancel(stored, TRANSACTION_ID)
    }

    @Test
    fun 결제사_취소가_실패해도_구매자는_실패로_닫힌_결제를_받는다() {
        givenStored(storedPayment(ORDER_TOTAL) { it.updateStatus(PaymentStatus.FAILED, errorMessage = CLOSED_REASON) })
        whenever(paymentService.cancel(any(), any())).thenThrow(IllegalStateException("결제사 장애"))

        val response = service.processPayment(request(), BUYER_ID)

        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
    }

    @Test
    fun 실패로_닫힌_뒤_실패가_늦게_오면_결제사_취소도_쿠폰과_포인트_반환도_없다() {
        givenStored(storedPayment(ORDER_TOTAL) { it.updateStatus(PaymentStatus.FAILED, errorMessage = CLOSED_REASON) })
        whenever(paymentService.processPayment(any())).thenAnswer { PaymentResult.failed(it.arguments[0] as Payment, "카드 한도 초과") }

        val response = service.processPayment(request(), BUYER_ID)

        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
        verify(paymentService, never()).cancel(any(), any())
        verifyNoInteractions(paymentEventService, paymentNotificationService, couponCommandService, pointCommandService)
    }

    @Test
    fun 실패로_닫힌_0원_결제는_결제사에_낸_돈이_없어_취소를_부르지_않는다() {
        givenStored(
            storedPayment(BigDecimal.ZERO, pointAmount = ORDER_TOTAL) {
                it.updateStatus(PaymentStatus.FAILED, errorMessage = CLOSED_REASON)
            }
        )

        val response = service.processPayment(request(pointAmount = ORDER_TOTAL), BUYER_ID)

        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
        verifyNoInteractions(paymentService)
    }

    @Test
    fun 이미_성공으로_저장된_결제에_같은_성공이_늦게_오면_결제사_취소도_이벤트도_없다() {
        givenStored(storedPayment(ORDER_TOTAL) { it.updateStatus(PaymentStatus.SUCCESS, transactionId = TRANSACTION_ID) })

        val response = service.processPayment(request(), BUYER_ID)

        assertThat(response.status).isEqualTo(PaymentStatus.SUCCESS)
        verify(paymentService, never()).cancel(any(), any())
        verifyNoInteractions(paymentEventService, paymentNotificationService, couponCommandService, pointCommandService)
    }

    @Test
    fun 결제사가_모르는_진행_중_결제는_실패로_닫고_쿠폰과_포인트를_돌려준다() {
        val stored = storedPayment(ORDER_TOTAL, pointAmount = BigDecimal("3000"), couponId = COUPON_ID) {}
        givenStored(stored)

        service.closePendingPayment(PAYMENT_ID)

        assertThat(stored.status).isEqualTo(PaymentStatus.FAILED)
        verify(couponCommandService).restoreCouponByPayment(COUPON_ID, BUYER_ID)
        verify(pointCommandService).restoreUsedPoints(eq(BUYER_ID), eq(PAYMENT_ID), eq(ORDER_ID), eq("use-restore-$PAYMENT_ID"), any())
        verify(paymentNotificationService).publishPaymentFailedNotification(stored)
        verify(paymentService, never()).cancel(any(), any())
        verifyNoInteractions(paymentEventService)
    }

    @Test
    fun 결제사가_성공했다고_답한_진행_중_결제는_성공으로_저장하고_완료와_적립_이벤트를_낸다() {
        val stored = storedPayment(ORDER_TOTAL, couponId = COUPON_ID) {}
        givenStored(stored)
        whenever(paymentService.findResult(stored)).thenReturn(PaymentResult.success(stored, TRANSACTION_ID))

        service.closePendingPayment(PAYMENT_ID)

        assertThat(stored.status).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(stored.transactionId).isEqualTo(TRANSACTION_ID)
        verify(paymentEventService).publishPaymentCompletedEvent(stored)
        verify(paymentEventService).publishPointEarnRequestEvent(stored, BigDecimal("0.01"))
        verifyNoInteractions(couponCommandService, pointCommandService)
    }

    @Test
    fun 결제사에_물어보지_못하면_진행_중으로_둔다() {
        val stored = storedPayment(ORDER_TOTAL) {}
        givenStored(stored)
        whenever(paymentService.findResult(stored)).thenThrow(IllegalStateException("결제사 장애"))

        assertThatThrownBy { service.closePendingPayment(PAYMENT_ID) }.isInstanceOf(IllegalStateException::class.java)

        assertThat(stored.status).isEqualTo(PaymentStatus.PENDING)
    }

    private fun givenStored(payment: Payment) {
        whenever(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment))
        whenever(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(payment)
    }

    private fun storedPayment(
        amount: BigDecimal,
        pointAmount: BigDecimal = BigDecimal.ZERO,
        couponId: Long? = null,
        close: (Payment) -> Unit
    ): Payment =
        Payment.create(
            orderId = ORDER_ID,
            userId = BUYER_ID,
            amount = amount,
            method = PaymentMethod.CREDIT_CARD,
            pointAmount = pointAmount,
            couponId = couponId
        ).withId().also(close)

    private fun Payment.withId(): Payment = also {
        BaseEntity::class.java.getDeclaredField("id").apply { isAccessible = true }.set(it, PAYMENT_ID)
    }

    private fun request(pointAmount: BigDecimal = BigDecimal.ZERO) = PaymentRequest(
        orderId = ORDER_ID,
        amount = ORDER_TOTAL,
        method = PaymentMethod.CREDIT_CARD,
        pointAmount = pointAmount
    )

    companion object {
        private const val PAYMENT_ID = 11L
        private const val ORDER_ID = 100L
        private const val BUYER_ID = 7L
        private const val COUPON_ID = 77L
        private const val TRANSACTION_ID = "tx-late"
        private const val CLOSED_REASON = "결제 결과를 확인하지 못함"
        private val ORDER_TOTAL = BigDecimal("30000")
    }
}
