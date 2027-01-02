package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.dto.request.OrderStatusUpdateRequest
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.enum.OrderCancelReason

interface OrderCommandService {
    fun createOrder(buyerId: Long, request: OrderCreateRequest): OrderResponse
    fun cancelOrder(buyerId: Long, orderId: Long): OrderResponse
    fun cancelPayingOrder(orderId: Long, reason: OrderCancelReason): Boolean
}
