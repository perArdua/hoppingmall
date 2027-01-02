package com.hoppingmall.order.order.domain.repository

import java.time.LocalDateTime

interface OpenStockConfirmation {
    val createdAt: LocalDateTime?
    val nextConfirmAt: LocalDateTime?
}
