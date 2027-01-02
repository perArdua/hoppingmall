package com.hoppingmall.product.inventory.domain.repository

import java.time.LocalDateTime

data class HeldQuantity(
    val productId: Long,
    val quantity: Long,
    val latestCreatedAt: LocalDateTime
)
