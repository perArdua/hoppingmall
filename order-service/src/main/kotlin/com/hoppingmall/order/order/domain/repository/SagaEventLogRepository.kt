package com.hoppingmall.order.order.domain.repository

import com.hoppingmall.order.order.domain.SagaEventLog
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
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
        AND (
            s.created_at < :paidCreatedBefore
            OR NOT EXISTS (SELECT 1 FROM orders o WHERE o.id = s.order_id AND o.status = 'PAID')
            OR EXISTS (
                SELECT 1 FROM saga_event_log_steps step
                WHERE step.saga_event_log_id = s.id AND step.step = 'TIMEOUT_CLAIMED'
            )
        )
        ORDER BY s.created_at ASC
        LIMIT $TIMEOUT_SCAN_LIMIT
    """,
        nativeQuery = true
    )
    fun findTimedOutSagas(
        @Param("createdBefore") createdBefore: LocalDateTime,
        @Param("paidCreatedBefore") paidCreatedBefore: LocalDateTime
    ): List<SagaEventLog>

    @Query(
        value = """
        SELECT s.* FROM saga_event_logs s
        JOIN orders o ON o.id = s.order_id
        WHERE s.timed_out = false
        AND s.remote_completed = false
        AND s.event_type = 'PAYMENT_COMPLETED'
        AND (s.next_confirm_at <= :now OR (s.next_confirm_at IS NULL AND s.created_at <= :firstCreatedBefore))
        AND o.status IN ('PAID', 'SHIPPED', 'DELIVERED', 'CANCEL_FAILED')
        AND NOT EXISTS (
            SELECT 1 FROM saga_event_log_steps step
            WHERE step.saga_event_log_id = s.id
            AND (step.step = 'REMOTE_COMPLETED' OR (step.step = 'TIMEOUT_CLAIMED' AND o.status = 'PAID'))
        )
        ORDER BY COALESCE(s.next_confirm_at, s.created_at), s.id
        LIMIT :batchSize
    """,
        nativeQuery = true
    )
    fun findDueConfirmations(
        @Param("now") now: LocalDateTime,
        @Param("firstCreatedBefore") firstCreatedBefore: LocalDateTime,
        @Param("batchSize") batchSize: Int
    ): List<SagaEventLog>

    @Modifying
    @Transactional
    @Query(
        value = """
        UPDATE saga_event_logs SET confirm_attempts = confirm_attempts + 1, next_confirm_at = :nextConfirmAt
        WHERE id = :id AND confirm_attempts = :seenAttempts AND timed_out = false AND remote_completed = false
    """,
        nativeQuery = true
    )
    fun claimConfirmation(
        @Param("id") id: Long,
        @Param("seenAttempts") seenAttempts: Int,
        @Param("nextConfirmAt") nextConfirmAt: LocalDateTime
    ): Int

    @Query(
        """
        SELECT MAX(s.createdAt) AS createdAt, MAX(s.nextConfirmAt) AS nextConfirmAt FROM SagaEventLog s
        WHERE s.orderId = :orderId
        AND s.eventType = 'PAYMENT_COMPLETED'
        AND s.timedOut = false
        AND s.remoteCompleted = false
        AND 'REMOTE_COMPLETED' NOT MEMBER OF s.completedSteps
    """
    )
    fun findOpenStockConfirmation(@Param("orderId") orderId: Long): OpenStockConfirmation?

    @Query(
        """
        SELECT DISTINCT s.orderId FROM SagaEventLog s
        WHERE s.orderId IN :orderIds
        AND s.eventType = 'PAYMENT_COMPLETED'
        AND s.timedOut = false
        AND s.remoteCompleted = false
        AND 'REMOTE_COMPLETED' NOT MEMBER OF s.completedSteps
    """
    )
    fun findOrderIdsWithOpenStockConfirmation(@Param("orderIds") orderIds: Collection<Long>): List<Long>

    companion object {
        const val TIMEOUT_SCAN_LIMIT = 100
    }
}
