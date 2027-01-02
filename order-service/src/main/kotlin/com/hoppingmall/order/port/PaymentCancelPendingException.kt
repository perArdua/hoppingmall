package com.hoppingmall.order.port

class PaymentCancelPendingException : RuntimeException("결제 취소 거절: 결제 진행 중")
