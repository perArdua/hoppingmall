package com.hoppingmall.outbox.scheduler

import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

@Component
class OutboxEventClaimer(
    private val outboxEventRepository: OutboxEventRepository,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock = Clock.systemDefaultZone()
) {

    private val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java)
    private val maxRetries = OutboxPublishResultRecorder.MAX_RETRIES
    private val transactionTemplate = TransactionTemplate(transactionManager)
    private val claimTransactionTemplate = TransactionTemplate(transactionManager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }
    private val emptyClaim = ClaimedBatch(emptyList(), LocalDateTime.MIN)

    @Value("\${outbox.publish.max-claim-age-ms:300000}")
    private var maxClaimAgeMs: Long = 300_000

    fun maxClaimAgeMs(): Long = maxClaimAgeMs

    fun claimLockedBatch(): ClaimedBatch =
        claimTransactionTemplate.execute {
            val ids = outboxEventRepository.lockUnprocessedEventIds(
                status = OutboxStatus.PENDING.name,
                retryStatus = OutboxStatus.FAILED.name,
                maxRetries = maxRetries,
                limit = BATCH_LIMIT,
                now = claimTimestamp()
            )
            if (ids.isEmpty()) return@execute emptyClaim
            val claimedAt = claimTimestamp()
            val updated = outboxEventRepository.claimEventsForPublish(
                ids = ids,
                nextStatus = OutboxStatus.RETRYING.name,
                updatedAt = claimedAt,
                pendingStatus = OutboxStatus.PENDING.name,
                failedStatus = OutboxStatus.FAILED.name,
                maxRetries = maxRetries
            )
            if (updated != ids.size) {
                logger.warn("Outbox batch claim updated $updated rows for ${ids.size} locked ids")
            }
            ClaimedBatch(ids, claimedAt)
        } ?: emptyClaim

    fun releaseClaims(events: List<OutboxEvent>, claimedAt: LocalDateTime) {
        if (events.isEmpty()) return
        transactionTemplate.executeWithoutResult {
            val ids = events.mapNotNull { it.id }
            val released = outboxEventRepository.releaseClaimedEvents(
                ids = ids,
                pendingStatus = OutboxStatus.PENDING,
                updatedAt = LocalDateTime.now(),
                claimedStatus = OutboxStatus.RETRYING,
                claimedAt = claimedAt
            )
            if (released < ids.size) {
                logger.warn(
                    "Outbox released $released of ${ids.size} claimed events to PENDING; " +
                        "the rest were re-claimed after claim at $claimedAt: ids=$ids"
                )
            }
        }
    }

    fun claimExpired(claimedAt: LocalDateTime): Boolean =
        claimAgeMs(claimedAt) > maxClaimAgeMs

    fun ensureClaimFresh(claimedAt: LocalDateTime) {
        val ageMs = claimAgeMs(claimedAt)
        if (ageMs > maxClaimAgeMs) throw ClaimExpiredException(ageMs)
    }

    fun claimTimestamp(): LocalDateTime = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)

    private fun claimAgeMs(claimedAt: LocalDateTime): Long =
        Duration.between(claimedAt, LocalDateTime.now(clock)).toMillis()

    class ClaimExpiredException(val ageMs: Long) : RuntimeException("Outbox claim expired after ${ageMs}ms")

    data class ClaimedBatch(val ids: List<Long>, val claimedAt: LocalDateTime)

    companion object {
        const val BATCH_LIMIT = 100
    }
}
