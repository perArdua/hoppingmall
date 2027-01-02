package com.hoppingmall.order.support

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.enum.OrderCancelReason
import com.hoppingmall.order.order.enum.OrderStatus

fun Order.advanceTo(status: OrderStatus) {
    if (status == OrderStatus.CANCELLED) cancel(OrderCancelReason.UNKNOWN) else updateStatus(status)
}
