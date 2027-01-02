package com.hoppingmall.order.port

class ReservationKeyConflictException : RuntimeException("재고 예약 거절: 같은 요청 키로 내용이 다른 예약 요청")
