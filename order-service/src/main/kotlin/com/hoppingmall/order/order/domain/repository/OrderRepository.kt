package com.hoppingmall.order.order.domain.repository

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.enum.OrderStatus
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.time.LocalDateTime

@Repository
interface OrderRepository : JpaRepository<Order, Long> {
    fun findByBuyerId(buyerId: Long, pageable: Pageable): Slice<Order>

    @Query(
        "SELECT o FROM Order o WHERE o.status NOT IN :hiddenStatuses " +
            "AND EXISTS (SELECT 1 FROM OrderItem i WHERE i.orderId = o.id AND i.sellerId = :sellerId) " +
            "ORDER BY o.id DESC"
    )
    fun findSellerOrders(
        @Param("sellerId") sellerId: Long,
        @Param("hiddenStatuses") hiddenStatuses: Collection<OrderStatus>,
        pageable: Pageable
    ): Slice<Order>

    @Query(
        "SELECT o FROM Order o WHERE o.status = :status " +
            "AND EXISTS (SELECT 1 FROM OrderItem i WHERE i.orderId = o.id AND i.sellerId = :sellerId) " +
            "ORDER BY o.id DESC"
    )
    fun findSellerOrdersByStatus(
        @Param("sellerId") sellerId: Long,
        @Param("status") status: OrderStatus,
        pageable: Pageable
    ): Slice<Order>

    @Query(value = "SELECT id FROM orders WHERE id = :id FOR UPDATE", nativeQuery = true)
    fun lockById(@Param("id") id: Long): Long?

    @Query(
        """
        SELECT CASE WHEN COUNT(s) > 0 THEN true ELSE false END
        FROM SagaEventLog s JOIN s.completedSteps step
        WHERE s.orderId = :orderId
        AND s.timedOut = false
        AND s.remoteCompleted = false
        AND step = 'TIMEOUT_CLAIMED'
    """
    )
    fun isHeldBySagaTimeout(@Param("orderId") orderId: Long): Boolean

    @Query(
        """
        SELECT CASE WHEN COUNT(r) > 0 THEN true ELSE false END
        FROM Refund r
        WHERE r.orderId = :orderId
        AND r.status <> com.hoppingmall.order.refund.enum.RefundStatus.REJECTED
        AND r.deletedAt IS NULL
    """
    )
    fun hasUnrejectedRefund(@Param("orderId") orderId: Long): Boolean

    @Query(
        """
        SELECT CASE WHEN COUNT(r) > 0 THEN true ELSE false END
        FROM Refund r
        WHERE r.orderId = :orderId
        AND r.status = com.hoppingmall.order.refund.enum.RefundStatus.COMPLETED
        AND r.deletedAt IS NULL
    """
    )
    fun hasCompletedRefund(@Param("orderId") orderId: Long): Boolean

    @Modifying(flushAutomatically = true)
    @Query(
        value = "UPDATE shippings SET status = 'CANCELLED', updated_at = NOW(6) WHERE order_id = :orderId AND status = 'PREPARING'",
        nativeQuery = true
    )
    fun cancelPreparingShipping(@Param("orderId") orderId: Long): Int

    fun findByStatusAndUpdatedAtBefore(status: OrderStatus, updatedBefore: LocalDateTime, pageable: Pageable): List<Order>
}
