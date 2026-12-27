package com.hoppingmall.order.order.domain.repository

import com.hoppingmall.order.order.domain.StockRestoration
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime

interface StockRestorationRepository : JpaRepository<StockRestoration, Long> {

    @Modifying(flushAutomatically = true)
    @Query(
        value = """
        INSERT INTO stock_restorations (order_id, status, attempts, next_attempt_at, created_at)
        VALUES (:orderId, :status, 0, :nextAttemptAt, :now)
        ON DUPLICATE KEY UPDATE order_id = order_id
    """,
        nativeQuery = true
    )
    fun insertIfAbsent(
        @Param("orderId") orderId: Long,
        @Param("status") status: String,
        @Param("now") now: LocalDateTime,
        @Param("nextAttemptAt") nextAttemptAt: LocalDateTime
    ): Int

    @Query(
        value = """
        SELECT * FROM stock_restorations
        WHERE status IN ('PENDING', 'RSV_ONLY') AND next_attempt_at <= :now
        ORDER BY next_attempt_at, id
        LIMIT :batchSize
    """,
        nativeQuery = true
    )
    fun findDue(@Param("now") now: LocalDateTime, @Param("batchSize") batchSize: Int): List<StockRestoration>

    @Modifying
    @Transactional
    @Query(
        value = """
        UPDATE stock_restorations SET attempts = attempts + 1, next_attempt_at = :nextAttemptAt
        WHERE id = :id AND status IN ('PENDING', 'RSV_ONLY') AND attempts = :seenAttempts
    """,
        nativeQuery = true
    )
    fun claim(
        @Param("id") id: Long,
        @Param("seenAttempts") seenAttempts: Int,
        @Param("nextAttemptAt") nextAttemptAt: LocalDateTime
    ): Int

    @Modifying
    @Transactional
    @Query(
        value = "UPDATE stock_restorations SET status = 'DONE', completed_at = :now WHERE order_id = :orderId AND status IN ('PENDING', 'RSV_ONLY')",
        nativeQuery = true
    )
    fun complete(@Param("orderId") orderId: Long, @Param("now") now: LocalDateTime): Int

    @Query("SELECT r.status FROM StockRestoration r WHERE r.orderId = :orderId")
    fun findStatusByOrderId(@Param("orderId") orderId: Long): String?

    fun countByStatusIn(statuses: Collection<String>): Long

    fun findFirstByStatusInOrderByCreatedAtAsc(statuses: Collection<String>): StockRestoration?

    @Query(
        value = "SELECT id FROM stock_restorations WHERE status = 'DONE' AND completed_at < :cutoff ORDER BY completed_at LIMIT :batchSize",
        nativeQuery = true
    )
    fun findFinishedIds(@Param("cutoff") cutoff: LocalDateTime, @Param("batchSize") batchSize: Int): List<Long>
}
