package com.hoppingmall.order.order.domain.repository

import com.hoppingmall.order.order.domain.SagaEventLog
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

interface SagaEventLogRepository : JpaRepository<SagaEventLog, Long> {
    fun existsByEventId(eventId: String): Boolean

    @EntityGraph(attributePaths = ["completedSteps"])
    fun findByEventId(eventId: String): SagaEventLog?

    @Query(
        value = """
        SELECT COUNT(*) AS pendingCount, MIN(s.created_at) AS oldestCreatedAt
        FROM saga_event_logs s
        JOIN orders o ON o.id = s.order_id
        WHERE s.timed_out = false
        AND s.remote_completed = false
        AND s.event_type = 'PAYMENT_COMPLETED'
        AND o.status IN ('PAID', 'SHIPPED', 'DELIVERED', 'CANCEL_FAILED')
        AND NOT EXISTS (
            SELECT 1 FROM saga_event_log_steps step
            WHERE step.saga_event_log_id = s.id AND step.step = 'REMOTE_COMPLETED'
        )
    """,
        nativeQuery = true
    )
    fun findPendingStockConfirmation(): PendingStockConfirmation

    @Query(
        value = """
        SELECT s.* FROM saga_event_logs s
        WHERE s.timed_out = false
        AND s.remote_completed = false
        AND s.event_type = 'PAYMENT_COMPLETED'
        AND s.created_at < :createdBefore
        AND NOT EXISTS (
            SELECT 1 FROM saga_event_log_steps step
            WHERE step.saga_event_log_id = s.id AND step.step = 'REMOTE_COMPLETED'
        )
        AND NOT EXISTS (
            SELECT 1 FROM orders o
            WHERE o.id = s.order_id AND o.status IN ('SHIPPED', 'DELIVERED', 'CANCEL_FAILED', 'CANCEL_REQUESTED')
        )
        ORDER BY s.created_at ASC
        LIMIT $TIMEOUT_SCAN_LIMIT
    """,
        nativeQuery = true
    )
    fun findTimedOutSagas(@Param("createdBefore") createdBefore: LocalDateTime): List<SagaEventLog>

    @Query(
        value = """
        SELECT s.* FROM saga_event_logs s
        JOIN orders o ON o.id = s.order_id
        WHERE s.timed_out = false
        AND s.remote_completed = false
        AND s.event_type = 'PAYMENT_COMPLETED'
        AND s.created_at < :createdBefore
        AND o.status IN ('SHIPPED', 'DELIVERED', 'CANCEL_FAILED')
        AND NOT EXISTS (
            SELECT 1 FROM saga_event_log_steps step
            WHERE step.saga_event_log_id = s.id AND step.step = 'REMOTE_COMPLETED'
        )
        ORDER BY s.created_at ASC
        LIMIT $TIMEOUT_SCAN_LIMIT
    """,
        nativeQuery = true
    )
    fun findOverdueConfirmationsOfLiveOrders(@Param("createdBefore") createdBefore: LocalDateTime): List<SagaEventLog>

    @Query(
        """
        SELECT MAX(s.createdAt) FROM SagaEventLog s
        WHERE s.orderId = :orderId
        AND s.eventType = 'PAYMENT_COMPLETED'
        AND s.timedOut = false
        AND s.remoteCompleted = false
        AND 'REMOTE_COMPLETED' NOT MEMBER OF s.completedSteps
    """
    )
    fun findOpenPaymentCompletedAt(@Param("orderId") orderId: Long): LocalDateTime?

    companion object {
        const val TIMEOUT_SCAN_LIMIT = 100
    }
}
