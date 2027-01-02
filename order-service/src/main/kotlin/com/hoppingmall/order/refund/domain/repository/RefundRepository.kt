package com.hoppingmall.order.refund.domain.repository

import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.enum.RefundStatus
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.time.LocalDateTime

@Repository
interface RefundRepository : JpaRepository<Refund, Long> {
    fun findByOrderIdAndStatusNot(orderId: Long, status: RefundStatus): List<Refund>
    fun findByOrderIdAndStatusAndDeletedAtIsNull(orderId: Long, status: RefundStatus): List<Refund>
    fun existsByOrderIdAndStatusInAndDeletedAtIsNull(orderId: Long, statuses: Collection<RefundStatus>): Boolean
    fun existsByOrderIdAndStatusAndIsFullRefundTrueAndDeletedAtIsNull(orderId: Long, status: RefundStatus): Boolean
    @Query(
        """
        SELECT i.orderItemId AS orderItemId, SUM(i.quantity) AS quantity
        FROM RefundItem i, Refund r
        WHERE i.refundId = r.id
        AND r.orderId = :orderId
        AND r.status = com.hoppingmall.order.refund.enum.RefundStatus.COMPLETED
        AND r.deletedAt IS NULL
        AND i.deletedAt IS NULL
        GROUP BY i.orderItemId
    """
    )
    fun findCompletedQuantities(@Param("orderId") orderId: Long): List<CompletedRefundQuantityProjection>

    fun findByBuyerId(buyerId: Long, pageable: Pageable): Slice<Refund>
    fun findBySellerId(sellerId: Long, pageable: Pageable): Slice<Refund>
    fun findByOrderIdOrderByIdAsc(orderId: Long): List<Refund>
    fun findBySellerIdAndStatusAndCompletedAtBetween(
        sellerId: Long, status: RefundStatus, startDate: LocalDateTime, endDate: LocalDateTime
    ): List<Refund>
}

interface CompletedRefundQuantityProjection {
    val orderItemId: Long
    val quantity: Long
}
