package com.hoppingmall.order.order.enum

enum class OrderStatus {
    CREATED,
    PAYING,
    PAID,
    SHIPPED,
    DELIVERED,
    CANCELLED,
    CANCEL_REQUESTED,
    CANCEL_FAILED,
    REFUNDED;

    fun isRecipientVisibleToSeller(): Boolean = this == PAID || this == SHIPPED
}
