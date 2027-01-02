package com.hoppingmall.payment.payment.dto

import com.hoppingmall.payment.payment.dto.response.PaymentResponse

data class PaymentCancellation(
    val payment: PaymentResponse,
    val alreadyCancelled: Boolean
)
