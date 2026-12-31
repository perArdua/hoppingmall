package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.payment.service.PaymentNotificationService
import com.hoppingmall.payment.payment.service.RefundPointsService
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import com.hoppingmall.payment.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.payment.refund.dto.event.RefundItemEvent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("취소된 결제의 환불 완료 이벤트는 재고를 돌리지 않고 주문을 닫지 않는다")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundOfCancelledPaymentTest {

    private val paymentRepository: PaymentRepository = mock()
    private val refundEventLogRepository: RefundEventLogRepository = mock()
    private val pointCommandService: PointCommandService = mock()
    private val refundPointsService: RefundPointsService = mock()
    private val couponCommandService: CouponCommandService = mock()
    private val paymentEventService: PaymentEventService = mock()
    private val paymentNotificationService: PaymentNotificationService = mock()
    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val orderCommandPort: OrderCommandPort = mock()
    private val productStatisticsPort: ProductStatisticsPort = mock()

    private val localOperationService = RefundLocalOperationService(
        paymentRepository, pointCommandService, couponCommandService, refundEventLogRepository,
        refundPointsService, paymentEventService, paymentNotificationService
    )

    private val consumer = RefundCompletionConsumer(
        refundEventLogRepository,
        localOperationService,
        inventoryCommandPort,
        orderCommandPort,
        productStatisticsPort,
        mock()
    )

    private var storedLog: RefundEventLog? = null

    @BeforeEach
    fun keepRefundLog() {
        whenever(refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)).thenAnswer { storedLog }
        whenever(refundEventLogRepository.save(any<RefundEventLog>())).thenAnswer { invocation ->
            invocation.getArgument<RefundEventLog>(0).also { storedLog = it }
        }
    }

    @Test
    fun 부분_환불이면_재고와_주문은_그대로_두고_나머지_처리는_한_번씩_끝낸다() {
        val payment = givenPayment(PaymentStatus.CANCELLED)

        repeat(2) { consumer.processRefundCompletion(refundEvent(isFullRefund = false)) }

        assertStockAndOrderUntouched()
        assertRestDoneOnce(isFullRefund = false)
        assertThat(payment.status).isEqualTo(PaymentStatus.CANCELLED)
    }

    @Test
    fun 전체_환불이면_예외_없이_결제_상태와_쿠폰까지_그대로_두고_나머지_처리는_한_번씩_끝낸다() {
        val payment = givenPayment(PaymentStatus.CANCELLED)

        repeat(2) { consumer.processRefundCompletion(refundEvent(isFullRefund = true)) }

        assertStockAndOrderUntouched()
        assertRestDoneOnce(isFullRefund = true)
        assertThat(payment.status).isEqualTo(PaymentStatus.CANCELLED)
        verify(paymentRepository, never()).save(any<Payment>())
        verifyNoInteractions(couponCommandService)
    }

    @Test
    fun 로컬_단계만_끝난_처리_기록이_남아_있어도_재고를_돌리지_않는다() {
        givenPayment(PaymentStatus.CANCELLED)
        storedLog = RefundEventLog(EVENT_ID, "REFUND_COMPLETED", REFUND_ID, ORDER_ID).apply {
            listOf(RefundEventLog.PAYMENT_UPDATED, RefundEventLog.COUPON_RESTORED, RefundEventLog.POINTS_REFUNDED)
                .forEach(::markStepCompleted)
        }

        consumer.processRefundCompletion(refundEvent(isFullRefund = false))

        assertStockAndOrderUntouched()
        assertThat(storedLog!!.isAllStepsCompleted()).isTrue()
        verifyNoInteractions(pointCommandService, paymentNotificationService)
    }

    @Test
    fun 성공한_결제의_전체_환불은_재고를_한_번_돌리고_주문을_한_번_닫는다() {
        val payment = givenPayment(PaymentStatus.SUCCESS)

        repeat(2) { consumer.processRefundCompletion(refundEvent(isFullRefund = true)) }

        verify(inventoryCommandPort, times(1)).increaseStock(PRODUCT_ID, 3, REQUEST_KEY)
        verify(orderCommandPort, times(1)).cancelOrder(ORDER_ID)
        verify(couponCommandService, times(1)).restoreCouponByOrder(ORDER_ID)
        assertRestDoneOnce(isFullRefund = true)
        assertThat(payment.status).isEqualTo(PaymentStatus.REFUNDED)
    }

    @Test
    fun 성공한_결제의_전체_환불이_재고_호출에서_한_번_실패해도_다시_오면_재고를_돌리고_주문을_닫는다() {
        val payment = givenPayment(PaymentStatus.SUCCESS)
        whenever(inventoryCommandPort.increaseStock(PRODUCT_ID, 3, REQUEST_KEY))
            .thenThrow(RuntimeException("재고 호출 실패"))
            .thenAnswer { }

        assertThatThrownBy { consumer.processRefundCompletion(refundEvent(isFullRefund = true)) }
            .isInstanceOf(RuntimeException::class.java)
        assertThat(payment.status).isEqualTo(PaymentStatus.REFUNDED)
        verifyNoInteractions(orderCommandPort)

        consumer.processRefundCompletion(refundEvent(isFullRefund = true))

        verify(inventoryCommandPort, times(2)).increaseStock(PRODUCT_ID, 3, REQUEST_KEY)
        verify(orderCommandPort, times(1)).cancelOrder(ORDER_ID)
        assertRestDoneOnce(isFullRefund = true)
    }

    @Test
    fun 포인트가_없는_환불도_처리_기록을_읽기_전에_결제_행을_잠근다() {
        givenPayment(PaymentStatus.SUCCESS)

        localOperationService.execute(
            refundEvent(isFullRefund = false), RefundEventLog(EVENT_ID, "REFUND_COMPLETED", REFUND_ID, ORDER_ID)
        )

        inOrder(refundEventLogRepository, paymentRepository) {
            verify(refundEventLogRepository).lockIdByEventId(EVENT_ID)
            verify(paymentRepository).findByIdForUpdate(PAYMENT_ID)
            verify(refundEventLogRepository).findByEventIdWithSteps(EVENT_ID)
        }
    }

    private fun assertStockAndOrderUntouched() {
        verifyNoInteractions(inventoryCommandPort, orderCommandPort)
    }

    private fun assertRestDoneOnce(isFullRefund: Boolean) {
        assertThat(storedLog!!.isAllStepsCompleted()).isTrue()
        verify(pointCommandService, times(1)).refundPoints(USER_ID, BigDecimal.ZERO, PAYMENT_ID, ORDER_ID, REFUND_ID)
        verify(refundPointsService, times(1)).reclaimForRefund(USER_ID, PAYMENT_ID, REFUND_ID, REFUND_AMOUNT, isFullRefund)
        verify(paymentNotificationService, times(1)).publishRefundCompletedNotification(
            refundId = REFUND_ID,
            orderId = ORDER_ID,
            paymentId = PAYMENT_ID,
            userId = USER_ID,
            refundAmount = REFUND_AMOUNT,
            transactionId = "tx-1447"
        )
        verify(productStatisticsPort, times(1)).incrementRefundStats(PRODUCT_ID, 3L, REFUND_AMOUNT, "$REQUEST_KEY-stat")
        verifyNoInteractions(paymentEventService)
    }

    private fun givenPayment(status: PaymentStatus): Payment {
        val payment = Payment.create(
            orderId = ORDER_ID, userId = USER_ID, amount = BigDecimal("50000"), method = PaymentMethod.CREDIT_CARD, couponId = COUPON_ID
        )
        payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-1447", completedAt = LocalDateTime.now())
        if (status != PaymentStatus.SUCCESS) {
            payment.updateStatus(status, transactionId = payment.transactionId, completedAt = payment.completedAt)
        }
        whenever(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(payment)
        whenever(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment))
        return payment
    }

    private fun refundEvent(isFullRefund: Boolean) = RefundCompletedEvent(
        eventId = EVENT_ID,
        refundId = REFUND_ID,
        orderId = ORDER_ID,
        paymentId = PAYMENT_ID,
        buyerId = USER_ID,
        refundAmount = REFUND_AMOUNT,
        pointRefundAmount = BigDecimal.ZERO,
        isFullRefund = isFullRefund,
        couponId = if (isFullRefund) COUPON_ID else null,
        items = listOf(RefundItemEvent(productId = PRODUCT_ID, quantity = 3, refundPrice = REFUND_AMOUNT, orderItemId = 11L))
    )

    companion object {
        private const val EVENT_ID = "refund-completed-1447"
        private const val REFUND_ID = 1447L
        private const val ORDER_ID = 14470L
        private const val PAYMENT_ID = 200L
        private const val USER_ID = 300L
        private const val COUPON_ID = 77L
        private const val PRODUCT_ID = 101L
        private const val REQUEST_KEY = "refund-1447-item-11"
        private val REFUND_AMOUNT = BigDecimal("30000")
    }
}
