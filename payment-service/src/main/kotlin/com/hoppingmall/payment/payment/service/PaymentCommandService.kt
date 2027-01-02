package com.hoppingmall.payment.payment.service

import com.hoppingmall.payment.payment.dto.PaymentCancellation
import com.hoppingmall.payment.payment.dto.request.PaymentRequest
import com.hoppingmall.payment.payment.dto.response.PaymentResponse

interface PaymentCommandService {
    fun processPayment(paymentRequest: PaymentRequest, userId: Long): PaymentResponse
    fun closePendingPayment(paymentId: Long)
    fun cancelPayment(paymentId: Long, userId: Long): PaymentResponse
    fun cancelPaymentInternal(paymentId: Long): PaymentResponse
    fun cancelOrConfirmCancelled(paymentId: Long): PaymentCancellation
    fun findPaymentIdByOrderId(orderId: Long): Long?
}
