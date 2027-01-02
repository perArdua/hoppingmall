package com.hoppingmall.product.inventory.domain.repository

import java.time.LocalDateTime

data class ExpiredReservation(
    val id: Long,
    val productId: Long,
    val reservationId: String,
    val expiresAt: LocalDateTime
)
