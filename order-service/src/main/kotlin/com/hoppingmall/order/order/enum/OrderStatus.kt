package com.hoppingmall.order.order.enum

import com.hoppingmall.order.shipping.enum.ShippingStatus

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

    fun isRecipientVisibleToSeller(ownShipping: ShippingStatus?): Boolean = when (this) {
        PAID, SHIPPED -> ownShipping != ShippingStatus.DELIVERED
        DELIVERED -> ownShipping == ShippingStatus.IN_TRANSIT
        else -> false
    }
}
