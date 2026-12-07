package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.coupon.service.CouponCommandService
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.payment.service.PaymentNotificationService
import com.hoppingmall.payment.payment.service.RefundPointsService
import com.hoppingmall.payment.point.service.PointCommandService
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import com.hoppingmall.payment.refund.dto.event.RefundCompletedEvent
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

@Service
class RefundLocalOperationService(
    private val paymentRepository: PaymentRepository,
    private val pointCommandService: PointCommandService,
    private val couponCommandService: CouponCommandService,
    private val refundEventLogRepository: RefundEventLogRepository,
    private val refundPointsService: RefundPointsService,
    private val paymentEventService: PaymentEventService,
    private val paymentNotificationService: PaymentNotificationService
) {

    @Transactional
    fun markStepAndSave(eventId: String, step: String) {
        val eventLog = refundEventLogRepository.findByEventIdWithSteps(eventId) ?: return
        eventLog.markStepCompleted(step)
        refundEventLogRepository.save(eventLog)
    }

    @Transactional
    fun execute(event: RefundCompletedEvent, eventLog: RefundEventLog) {
        refundEventLogRepository.lockIdByEventId(event.eventId)
        refundEventLogRepository.findByEventIdWithSteps(event.eventId)?.completedSteps?.toList()?.forEach(eventLog::markStepCompleted)
        if (event.pointRefundAmount > BigDecimal.ZERO) {
            paymentRepository.findByIdForUpdate(event.paymentId)
        }
        val refundedPayment by lazy { paymentRepository.findByIdOrNull(event.paymentId) }

        if (event.isFullRefund) {
            if (!eventLog.isStepCompleted(RefundEventLog.PAYMENT_UPDATED)) {
                val payment = refundedPayment
                if (payment != null) {
                    payment.updateStatus(
                        newStatus = PaymentStatus.REFUNDED,
                        transactionId = payment.transactionId,
                        completedAt = payment.completedAt
                    )
                    paymentRepository.save(payment)
                }
                eventLog.markStepCompleted(RefundEventLog.PAYMENT_UPDATED)
            }

            if (!eventLog.isStepCompleted(RefundEventLog.COUPON_RESTORED) && event.couponId != null) {
                couponCommandService.restoreCouponByOrder(event.orderId)
                eventLog.markStepCompleted(RefundEventLog.COUPON_RESTORED)
            }
        } else {
            eventLog.markStepCompleted(RefundEventLog.PAYMENT_UPDATED)
            eventLog.markStepCompleted(RefundEventLog.COUPON_RESTORED)
        }

        if (!eventLog.isStepCompleted(RefundEventLog.POINTS_REFUNDED)) {
            pointCommandService.refundPoints(
                userId = event.buyerId,
                amount = event.pointRefundAmount,
                paymentId = event.paymentId,
                orderId = event.orderId,
                refundId = event.refundId
            )
            refundPointsService.reclaimForRefund(
                userId = event.buyerId,
                paymentId = event.paymentId,
                refundId = event.refundId,
                refundAmount = event.refundAmount,
                isFullRefund = event.isFullRefund
            )
            val refundCounted = paymentRepository.addRefundedAmountUnlessCancelled(event.paymentId, event.refundAmount) > 0
            if (refundCounted) {
                refundedPayment?.let {
                    paymentEventService.publishMembershipRefundRevertEvent(it, event.refundId, event.refundAmount)
                }
            }
            paymentNotificationService.publishRefundCompletedNotification(
                refundId = event.refundId,
                orderId = event.orderId,
                paymentId = event.paymentId,
                userId = event.buyerId,
                refundAmount = event.refundAmount,
                transactionId = refundedPayment?.transactionId
            )
            eventLog.markStepCompleted(RefundEventLog.POINTS_REFUNDED)
        }

        refundEventLogRepository.save(eventLog)
    }
}
