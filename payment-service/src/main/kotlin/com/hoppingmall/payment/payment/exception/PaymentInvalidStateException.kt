package com.hoppingmall.payment.payment.exception

import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.exception.code.PaymentErrorCode

class PaymentInvalidStateException(
    val status: PaymentStatus? = null
) : PaymentException(PaymentErrorCode.PAYMENT_INVALID_STATE)
