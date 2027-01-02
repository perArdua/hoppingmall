package com.hoppingmall.order.order.domain.repository

import java.time.LocalDateTime

interface PendingStockConfirmation {
    val pendingCount: Long
    val oldestCreatedAt: LocalDateTime?
}
