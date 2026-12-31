package com.hoppingmall.order.port

class InventoryRequestRefusedException(
    val status: InventoryRefusalStatus,
    val errorCode: String?,
    cause: Throwable? = null
) : RuntimeException("재고 예약 거절: status=$status, code=$errorCode", cause)

enum class InventoryRefusalStatus { INVALID_REQUEST, NOT_FOUND, UNTRUSTED_CALLER, CONFLICT }
