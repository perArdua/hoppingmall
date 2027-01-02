package com.hoppingmall.payment.payment.service

import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.dto.PaymentCancellation
import com.hoppingmall.payment.payment.dto.PaymentResult
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.dto.request.PaymentRequest
import com.hoppingmall.payment.payment.dto.response.PaymentResponse
import com.hoppingmall.payment.payment.exception.PaymentAccessDeniedException
import com.hoppingmall.payment.payment.exception.PaymentCancelInProgressException
import com.hoppingmall.payment.payment.exception.PaymentDirectCancelNotAllowedException
import com.hoppingmall.payment.payment.exception.PaymentDuplicateException
import com.hoppingmall.payment.payment.exception.PaymentInvalidAmountException
import com.hoppingmall.payment.payment.exception.PaymentInvalidStateException
import com.hoppingmall.payment.payment.exception.PaymentNotFoundException
import com.hoppingmall.payment.payment.exception.PaymentOrderNotFoundException
import com.hoppingmall.payment.payment.exception.PaymentOrderNotPayableException
import com.hoppingmall.payment.payment.exception.PaymentOrderUnavailableException
import com.hoppingmall.payment.point.exception.PointUseExceedsPayableException
import com.hoppingmall.payment.point.exception.PointUseUnitInvalidException
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.point.service.strategy.PointEarnRateStrategy
import com.hoppingmall.payment.port.OrderSummary
import com.hoppingmall.payment.port.OrderSummaryQueryPort
import com.hoppingmall.payment.port.exception.OrderSummaryQueryFailedException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal

@Service
class PaymentCommandServiceImpl(
    private val paymentRepository: PaymentRepository,
    private val paymentService: PaymentService,
    private val paymentEventService: PaymentEventService,
    private val paymentNotificationService: PaymentNotificationService,
    private val couponCommandService: CouponCommandService,
    private val paymentMetrics: PaymentMetrics,
    private val pointEarnRateStrategy: PointEarnRateStrategy,
    private val orderSummaryQueryPort: OrderSummaryQueryPort,
    transactionManager: PlatformTransactionManager,
    private val pointCommandService: PointCommandService
) : PaymentCommandService {

    private val transactionTemplate = TransactionTemplate(transactionManager)

    private val log = LoggerFactory.getLogger(javaClass)

    override fun processPayment(paymentRequest: PaymentRequest, userId: Long): PaymentResponse = paymentMetrics.recordProcessingTime {
        val pointAmount = paymentRequest.pointAmount
        if (pointAmount.stripTrailingZeros().scale() > 0) {
            throw PointUseUnitInvalidException()
        }
        verifyOrder(paymentRequest, userId)

        var couponDiscountAmount = BigDecimal.ZERO
        var couponId: Long? = null

        val savedPayment = try {
            transactionTemplate.execute {
                if (paymentRequest.couponId != null) {
                    couponDiscountAmount = couponCommandService.useCoupon(
                        userId = userId,
                        couponId = paymentRequest.couponId,
                        orderAmount = paymentRequest.amount,
                        orderId = paymentRequest.orderId
                    )
                    couponId = paymentRequest.couponId
                }

                val payableAfterCoupon = paymentRequest.amount.subtract(couponDiscountAmount)
                if (pointAmount > payableAfterCoupon) {
                    throw PointUseExceedsPayableException()
                }

                val payment = Payment.create(
                    orderId = paymentRequest.orderId,
                    userId = userId,
                    amount = payableAfterCoupon.subtract(pointAmount),
                    method = paymentRequest.method,
                    pointAmount = pointAmount,
                    couponId = couponId,
                    couponDiscountAmount = couponDiscountAmount
                )

                val saved = paymentRepository.save(payment)
                if (pointAmount.signum() > 0) {
                    pointCommandService.useForPayment(userId, saved.id!!, saved.orderId, pointAmount)
                }
                saved
            }!!
        } catch (e: DataIntegrityViolationException) {
            log.warn("같은 주문의 결제가 이미 있어 결제 요청 거절: orderId={}, userId={}", paymentRequest.orderId, userId)
            throw PaymentDuplicateException()
        }

        val paymentResult = if (savedPayment.isZeroAmount()) {
            PaymentResult.zeroAmount(savedPayment)
        } else {
            paymentService.processPayment(savedPayment)
        }

        PaymentResponse.from(recordResult(savedPayment.id!!, paymentResult, findEarnRate(savedPayment)))
    }

    override fun closePendingPayment(paymentId: Long) {
        val payment = paymentRepository.findByIdOrNull(paymentId) ?: throw PaymentNotFoundException()
        val result = paymentService.findResult(payment) ?: PaymentResult.failed(payment, UNKNOWN_RESULT_MESSAGE)
        recordResult(paymentId, result, if (result.isSuccess) findEarnRate(payment) else null)
    }

    private fun findEarnRate(payment: Payment): BigDecimal? =
        if (payment.amount > BigDecimal.ZERO) pointEarnRateStrategy.getEarnRate(payment.userId) else null

    private fun recordResult(paymentId: Long, result: PaymentResult, earnRate: BigDecimal?): Payment {
        val recorded = transactionTemplate.execute {
            val payment = paymentRepository.findByIdForUpdate(paymentId) ?: throw PaymentNotFoundException()
            if (payment.isPending()) saveResult(payment, result, earnRate) else payment
        }!!

        if (recorded.isFailed() && result.isSuccess && !recorded.isZeroAmount()) {
            cancelAtGateway(recorded, result.transactionId!!)
        }
        return recorded
    }

    private fun saveResult(payment: Payment, result: PaymentResult, earnRate: BigDecimal?): Payment {
        val saved = paymentRepository.save(updatePaymentWithResult(payment, result))

        if (saved.status == PaymentStatus.SUCCESS) {
            log.info("결제 성공: paymentId={}, orderId={}, userId={}, amount={}", saved.id, saved.orderId, saved.userId, saved.amount)
            paymentMetrics.recordPaymentCompleted(saved.amount, saved.method.name)
            publishPaymentEvents(saved, earnRate)
        }

        if (saved.status == PaymentStatus.FAILED) {
            log.warn("결제 실패: paymentId={}, orderId={}, userId={}, error={}", saved.id, saved.orderId, saved.userId, saved.errorMessage)
            paymentMetrics.recordPaymentFailed()
            if (saved.couponId != null) {
                couponCommandService.restoreCouponByPayment(saved.couponId, saved.userId)
            }
            restoreUsedPoints(saved, "use-restore-${saved.id}", "결제 실패 포인트 반환")
            paymentNotificationService.publishPaymentFailedNotification(saved)
        }

        return saved
    }

    private fun cancelAtGateway(payment: Payment, transactionId: String) {
        try {
            paymentService.cancel(payment, transactionId)
            log.warn("실패로 닫힌 결제의 늦은 성공을 결제사에서 취소: paymentId={}, orderId={}, transactionId={}", payment.id, payment.orderId, transactionId)
        } catch (e: Exception) {
            log.error("실패로 닫힌 결제의 늦은 성공을 결제사에서 취소하지 못함: paymentId={}, orderId={}, transactionId={}", payment.id, payment.orderId, transactionId, e)
        }
    }

    @Transactional
    override fun cancelPayment(paymentId: Long, userId: Long): PaymentResponse {
        val payment = paymentRepository.findByIdForUpdate(paymentId)
            ?: throw PaymentNotFoundException()

        if (payment.userId != userId) {
            throw PaymentAccessDeniedException()
        }

        if (payment.isCancellable() && !findOrder(payment.orderId).isAwaitingPayment()) {
            throw PaymentDirectCancelNotAllowedException()
        }

        return executeCancelPayment(payment).payment
    }

    @Transactional
    override fun cancelPaymentInternal(paymentId: Long): PaymentResponse = cancelOrConfirmCancelled(paymentId).payment

    @Transactional
    override fun cancelOrConfirmCancelled(paymentId: Long): PaymentCancellation {
        val payment = paymentRepository.findByIdForUpdate(paymentId)
            ?: throw PaymentNotFoundException()

        return executeCancelPayment(payment)
    }

    override fun findPaymentIdByOrderId(orderId: Long): Long? = paymentRepository.findByActiveOrderId(orderId)?.id

    private fun executeCancelPayment(payment: Payment): PaymentCancellation {
        if (payment.isCancelled()) {
            log.info("이미 취소된 결제의 취소 요청: paymentId={}, orderId={}", payment.id, payment.orderId)
            return PaymentCancellation(PaymentResponse.from(payment), alreadyCancelled = true)
        }
        if (payment.isPending()) {
            log.warn("진행 중인 결제의 취소 요청 거절: paymentId={}, orderId={}", payment.id, payment.orderId)
            throw PaymentCancelInProgressException()
        }
        payment.updateStatus(
            newStatus = PaymentStatus.CANCELLED,
            transactionId = payment.transactionId,
            completedAt = payment.completedAt
        )
        val cancelledPayment = paymentRepository.save(payment)

        if (cancelledPayment.couponId != null) {
            couponCommandService.restoreCouponByOrder(cancelledPayment.orderId)
        }
        restoreUsedPoints(cancelledPayment, "use-cancel-${cancelledPayment.id}", "결제 취소 포인트 반환")

        paymentMetrics.recordPaymentCancelled()
        paymentEventService.publishPaymentCancelledEvent(cancelledPayment)
        paymentEventService.publishMembershipCancelRevertEvent(cancelledPayment)
        paymentNotificationService.publishPaymentCancelledNotification(cancelledPayment)

        log.info("결제 취소: paymentId={}, orderId={}, userId={}", payment.id, payment.orderId, payment.userId)
        return PaymentCancellation(PaymentResponse.from(cancelledPayment), alreadyCancelled = false)
    }

    private fun restoreUsedPoints(payment: Payment, eventId: String, reason: String) {
        if (payment.pointAmount.signum() <= 0) return
        pointCommandService.restoreUsedPoints(payment.userId, payment.id!!, payment.orderId, eventId, reason)
    }

    private fun verifyOrder(paymentRequest: PaymentRequest, userId: Long) {
        val order = findOrder(paymentRequest.orderId)
        if (order.buyerId != userId) {
            throw PaymentAccessDeniedException()
        }
        if (!order.isAwaitingPayment()) {
            throw PaymentOrderNotPayableException()
        }
        if (order.totalAmount.compareTo(paymentRequest.amount) != 0) {
            throw PaymentInvalidAmountException()
        }
    }

    private fun findOrder(orderId: Long): OrderSummary {
        val order = try {
            orderSummaryQueryPort.findOrder(orderId)
        } catch (e: OrderSummaryQueryFailedException) {
            log.warn("주문 조회 실패로 결제 요청 거절: orderId={}", orderId)
            throw PaymentOrderUnavailableException()
        }
        return order ?: throw PaymentOrderNotFoundException()
    }

    private fun updatePaymentWithResult(payment: Payment, result: PaymentResult): Payment {
        if (result.isSuccess) {
            payment.updateStatus(
                newStatus = PaymentStatus.SUCCESS,
                transactionId = result.transactionId,
                completedAt = result.completedAt
            )
        } else {
            payment.updateStatus(
                newStatus = PaymentStatus.FAILED,
                errorMessage = result.errorMessage
            )
        }
        return payment
    }

    private fun publishPaymentEvents(payment: Payment, earnRate: BigDecimal? = null) {
        paymentEventService.publishPaymentCompletedEvent(payment)

        if (payment.amount > BigDecimal.ZERO && earnRate != null) {
            paymentEventService.publishPointEarnRequestEvent(payment, earnRate)
            paymentEventService.publishMembershipUpdateEvent(payment)
        }
        paymentNotificationService.publishPaymentCompletedNotification(payment)
    }

    companion object {
        private const val UNKNOWN_RESULT_MESSAGE = "결제 결과를 확인하지 못해 결제를 종료했습니다."
    }
}
