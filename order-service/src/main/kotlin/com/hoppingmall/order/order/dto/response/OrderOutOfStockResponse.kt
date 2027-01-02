package com.hoppingmall.order.order.dto.response

import java.time.LocalDateTime

data class OrderOutOfStockResponse(
    val items: List<OrderShortStock>
)

data class OrderShortStock(
    val productId: Long,
    val mayReturn: Boolean,
    val heldQuantity: Long,
    val heldUntil: LocalDateTime?
)
