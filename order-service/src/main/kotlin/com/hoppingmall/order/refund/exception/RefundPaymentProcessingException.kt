package com.hoppingmall.order.refund.exception

import com.hoppingmall.order.refund.exception.code.RefundErrorCode

class RefundPaymentProcessingException(
    errorCode: RefundErrorCode,
    val retryAfterSeconds: Long
) : RefundException(errorCode)
