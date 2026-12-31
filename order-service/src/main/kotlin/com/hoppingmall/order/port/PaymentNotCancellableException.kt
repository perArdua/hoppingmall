package com.hoppingmall.order.port

class PaymentNotCancellableException(paymentStatus: String) : RuntimeException("결제 취소 거절: 취소할 수 없는 결제, status=$paymentStatus")
