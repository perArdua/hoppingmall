package com.hoppingmall.order.order.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import java.time.LocalDateTime

@Entity
@Table(
    name = "stock_restorations",
    indexes = [
        Index(name = "uk_stock_restorations_order_id", columnList = "order_id", unique = true),
        Index(name = "idx_stock_restorations_status_next_attempt_at", columnList = "status, next_attempt_at"),
        Index(name = "idx_stock_restorations_status_completed_at", columnList = "status, completed_at")
    ]
)
class StockRestoration(
    @Column(name = "order_id", nullable = false)
    val orderId: Long,

    @Column(nullable = false, length = 10)
    val status: String,

    @Column(nullable = false)
    val attempts: Int,

    @Column(name = "next_attempt_at", nullable = false)
    val nextAttemptAt: LocalDateTime,

    @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime,

    @Column(name = "completed_at")
    val completedAt: LocalDateTime? = null
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    companion object {
        const val PENDING = "PENDING"
        const val RESERVATIONS_ONLY = "RSV_ONLY"
        const val DONE = "DONE"
        val UNFINISHED = setOf(PENDING, RESERVATIONS_ONLY)
    }
}
