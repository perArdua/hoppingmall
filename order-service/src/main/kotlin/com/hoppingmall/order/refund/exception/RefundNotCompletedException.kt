package com.hoppingmall.order.refund.exception

import com.hoppingmall.order.refund.exception.code.RefundErrorCode

class RefundNotCompletedException : RefundException(RefundErrorCode.REFUND_NOT_COMPLETED)
