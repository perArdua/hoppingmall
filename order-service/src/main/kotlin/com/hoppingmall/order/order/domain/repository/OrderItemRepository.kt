package com.hoppingmall.order.order.domain.repository

import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.dto.SalesAggregation
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.time.LocalDateTime

@Repository
interface OrderItemRepository : JpaRepository<OrderItem, Long> {
    fun findByOrderId(orderId: Long): List<OrderItem>

    fun existsByOrderIdAndSellerId(orderId: Long, sellerId: Long): Boolean

    fun findByOrderIdIn(orderIds: List<Long>): List<OrderItem>

    fun findByOrderIdInAndSellerId(orderIds: Collection<Long>, sellerId: Long): List<OrderItem>

    fun findByReservationIdIn(reservationIds: Collection<String>): List<OrderItem>

    @Query(
        value = """
            SELECT oi.* FROM order_items oi
            JOIN orders o ON oi.order_id = o.id
            LEFT JOIN shippings s ON s.order_id = o.id AND s.status = 'DELIVERED' AND s.deleted_at IS NULL
              AND (s.seller_id = oi.seller_id OR s.seller_id IS NULL)
            WHERE oi.seller_id = :sellerId
              AND (o.status = 'DELIVERED' OR (o.status = 'REFUNDED' AND s.id IS NOT NULL))
              AND COALESCE(s.delivered_at, CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END) >= :startDate
              AND COALESCE(s.delivered_at, CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END) < :endDate
              AND oi.deleted_at IS NULL
              AND o.deleted_at IS NULL
        """,
        nativeQuery = true
    )
    fun findDeliveredItemsBySellerAndPeriod(
        @Param("sellerId") sellerId: Long,
        @Param("startDate") startDate: LocalDateTime,
        @Param("endDate") endDate: LocalDateTime
    ): List<OrderItem>

    @Query(
        value = """
            SELECT oi.product_id AS productId,
                   SUM(oi.quantity) AS totalQuantity,
                   SUM(oi.total_price) AS totalAmount
            FROM order_items oi
            JOIN orders o ON oi.order_id = o.id
            WHERE o.status IN (:statuses)
              AND oi.deleted_at IS NULL
              AND o.deleted_at IS NULL
            GROUP BY oi.product_id
        """,
        nativeQuery = true
    )
    fun aggregateSalesByProduct(@Param("statuses") statuses: List<String>): List<SalesAggregation>
}
