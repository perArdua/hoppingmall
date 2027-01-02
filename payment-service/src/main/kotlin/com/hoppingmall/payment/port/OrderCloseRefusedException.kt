package com.hoppingmall.payment.port

sealed class OrderCloseRefusedException(message: String) : RuntimeException(message)

class OrderToCloseNotFoundException(orderId: Long) :
    OrderCloseRefusedException("주문 닫기 거절: 주문 없음 orderId=$orderId")

class OrderRefundIncompleteException(orderId: Long) :
    OrderCloseRefusedException("주문 닫기 거절: 완료된 전체 환불 없음(RFD014) orderId=$orderId")

class OrderNotClosableException(orderId: Long, status: String) :
    OrderCloseRefusedException("주문 닫기 거절: 닫을 수 없는 상태(ORD003) orderId=$orderId, status=$status")
