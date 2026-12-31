package com.hoppingmall.order.port

import java.time.Instant

data class ShortStock(
    val productId: Long,
    val heldQuantity: Long,
    val mayReturn: Boolean,
    val heldUntil: Instant?
)
