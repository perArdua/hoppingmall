package com.hoppingmall.order.refund.domain.repository

import com.hoppingmall.order.refund.dto.RefundAggregation
import com.hoppingmall.order.refund.domain.RefundItem
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.LocalDateTime

@Repository
interface RefundItemRepository : JpaRepository<RefundItem, Long> {
    fun findByRefundId(refundId: Long): List<RefundItem>
    fun findByRefundIdIn(refundIds: List<Long>): List<RefundItem>

    @Query(
        value = """
            SELECT ri.order_item_id AS orderItemId,
                   COALESCE(SUM(ri.quantity), 0) AS totalRefundedQuantity,
                   COALESCE(SUM(ri.refund_price), 0) AS totalRefundedAmount
            FROM refund_items ri
            JOIN refunds r ON ri.refund_id = r.id
            WHERE r.order_id = :orderId
              AND r.status NOT IN ('REJECTED')
              AND ri.deleted_at IS NULL
              AND r.deleted_at IS NULL
            GROUP BY ri.order_item_id
        """,
        nativeQuery = true
    )
    fun findRefundedQuantitiesByOrderId(@Param("orderId") orderId: Long): List<RefundedQuantityProjection>

    @Query(
        value = """
            SELECT ri.order_item_id AS orderItemId,
                   r.status AS status,
                   COALESCE(SUM(ri.quantity), 0) AS quantity
            FROM refund_items ri
            JOIN refunds r ON ri.refund_id = r.id
            WHERE r.order_id = :orderId
              AND r.status <> 'REJECTED'
              AND ri.deleted_at IS NULL
              AND r.deleted_at IS NULL
            GROUP BY ri.order_item_id, r.status
        """,
        nativeQuery = true
    )
    fun findRefundQuantitiesByStatus(@Param("orderId") orderId: Long): List<RefundStatusQuantityProjection>

    @Query(
        value = """
            SELECT ri.product_id AS productId,
                   SUM(ri.quantity) AS totalQuantity,
                   SUM(ri.refund_price) AS totalAmount
            FROM refund_items ri
            JOIN refunds r ON ri.refund_id = r.id
            WHERE r.status = :status
              AND ri.deleted_at IS NULL
              AND r.deleted_at IS NULL
            GROUP BY ri.product_id
        """,
        nativeQuery = true
    )
    fun aggregateRefundsByProduct(@Param("status") status: String): List<RefundAggregation>

    @Query(
        value = """
            SELECT r.id AS refundId,
                   SUM(ri.product_price * ri.quantity) - r.return_shipping_fee AS saleAmount,
                   r.return_shipping_fee AS returnShippingFee
            FROM refunds r
            JOIN refund_items ri ON ri.refund_id = r.id AND ri.deleted_at IS NULL
            JOIN orders o ON o.id = r.order_id AND o.deleted_at IS NULL
            LEFT JOIN shippings s ON s.order_id = o.id AND s.status = 'DELIVERED' AND s.deleted_at IS NULL
              AND (s.seller_id = r.seller_id OR s.seller_id IS NULL)
            WHERE r.seller_id = :sellerId
              AND r.status = 'COMPLETED'
              AND r.deleted_at IS NULL
              AND (o.status = 'DELIVERED' OR (o.status = 'REFUNDED' AND s.id IS NOT NULL))
              AND GREATEST(
                    r.completed_at,
                    COALESCE(s.delivered_at, CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END)
                  ) >= :startDate
              AND GREATEST(
                    r.completed_at,
                    COALESCE(s.delivered_at, CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END)
                  ) < :endDate
            GROUP BY r.id, r.return_shipping_fee
            ORDER BY r.id
        """,
        nativeQuery = true
    )
    fun findSettlementRefundsBySellerAndPeriod(
        @Param("sellerId") sellerId: Long,
        @Param("startDate") startDate: LocalDateTime,
        @Param("endDate") endDate: LocalDateTime
    ): List<SettlementRefundProjection>
}

interface SettlementRefundProjection {
    val refundId: Long
    val saleAmount: BigDecimal
    val returnShippingFee: BigDecimal
}

interface RefundedQuantityProjection {
    val orderItemId: Long
    val totalRefundedQuantity: Long
    val totalRefundedAmount: BigDecimal
}

interface RefundStatusQuantityProjection {
    val orderItemId: Long
    val status: String
    val quantity: Long
}
