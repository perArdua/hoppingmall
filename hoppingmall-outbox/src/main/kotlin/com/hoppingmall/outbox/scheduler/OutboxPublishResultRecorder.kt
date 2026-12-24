package com.hoppingmall.outbox.scheduler

import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.kafka.support.SendResult
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class OutboxPublishResultRecorder(
    private val outboxEventRepository: OutboxEventRepository,
    private val outboxMetrics: OutboxMetrics
) {

    private val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java)
    private val maxRetries = MAX_RETRIES

    @Value("\${outbox.publish.conversion-retry-wait-ms:60000}")
    private var conversionRetryWaitMs: Long = 60_000

    @PostConstruct
    fun verifyConversionRetryWait() {
        check(conversionRetryWaitMs > 0) {
            "Outbox publisher cannot start: outbox.publish.conversion-retry-wait-ms must be positive but was " +
                "$conversionRetryWaitMs; without a wait a full batch of events this instance cannot convert " +
                "would be claimed again without end"
        }
    }

    fun conversionRetryWaitMs(): Long = conversionRetryWaitMs

    fun markClaimedPublished(results: List<Pair<OutboxEvent, SendResult<String, Any>>>, claimedAt: LocalDateTime) {
        val now = LocalDateTime.now()
        val updated = outboxEventRepository.markClaimedEventsProcessed(
            ids = results.mapNotNull { it.first.id },
            publishedStatus = OutboxStatus.PUBLISHED.name,
            processedAt = now,
            updatedAt = now,
            claimedStatus = OutboxStatus.RETRYING.name,
            claimedAt = claimedAt
        )
        if (updated < results.size) {
            logger.warn(
                "Outbox completion marked $updated of ${results.size} published events; " +
                    "the rest were re-claimed after claim at $claimedAt: ids=${results.map { it.first.id }}"
            )
        }
        results.forEach { (event, result) ->
            outboxMetrics.recordOutboxPublished(event.topic)
            outboxMetrics.recordPublishLatency(event.createdAt)
            logger.info("Outbox event published successfully: " +
                "eventId=${event.id}, topic=${event.topic}, " +
                "offset=${result.recordMetadata.offset()}")
        }
    }

    fun recordFailure(event: OutboxEvent, throwable: Throwable, claimedAt: LocalDateTime) {
        val eventId = event.id ?: return
        applyFailure(event, throwable)
        val updated = outboxEventRepository.markClaimedEventFailed(
            id = eventId,
            status = event.status,
            errorMessage = event.errorMessage,
            retryCount = event.retryCount,
            processed = event.processed,
            processedAt = event.processedAt,
            updatedAt = event.updatedAt,
            claimedStatus = OutboxStatus.RETRYING,
            claimedAt = claimedAt
        )
        if (updated == 0) {
            logger.warn("Outbox event $eventId was re-claimed after claim at $claimedAt; skipped failure mark")
        }
    }

    fun recordConversionFailure(event: OutboxEvent, throwable: Throwable, claimedAt: LocalDateTime) {
        val eventId = event.id ?: return
        applyFailure(event, throwable)
        val updated = outboxEventRepository.markClaimedEventConversionFailed(
            id = eventId,
            status = event.status,
            errorMessage = event.errorMessage,
            retryCount = event.retryCount,
            processed = event.processed,
            processedAt = event.processedAt,
            nextAttemptAt = if (event.processed) null else nextAttemptAt(claimedAt),
            updatedAt = event.updatedAt,
            claimedStatus = OutboxStatus.RETRYING,
            claimedAt = claimedAt
        )
        if (updated == 0) {
            logger.warn("Outbox event $eventId was re-claimed after claim at $claimedAt; skipped failure mark")
        }
    }

    fun deferUnknownType(event: OutboxEvent, claimedAt: LocalDateTime): Boolean {
        val eventId = event.id ?: return false
        val updated = outboxEventRepository.deferClaimedEvent(
            id = eventId,
            pendingStatus = OutboxStatus.PENDING,
            errorMessage = "Unknown event type: ${event.eventType}; " +
                "deferred without using a retry because this instance has no schema for it",
            nextAttemptAt = nextAttemptAt(claimedAt),
            updatedAt = LocalDateTime.now(),
            claimedStatus = OutboxStatus.RETRYING,
            claimedAt = claimedAt
        )
        if (updated == 0) {
            logger.warn("Outbox event $eventId was re-claimed after claim at $claimedAt; skipped deferral")
            return false
        }
        outboxMetrics.recordOutboxDeferred()
        return true
    }

    private fun nextAttemptAt(claimedAt: LocalDateTime): LocalDateTime =
        claimedAt.plus(Duration.ofMillis(conversionRetryWaitMs))

    private fun applyFailure(event: OutboxEvent, throwable: Throwable) {
        val errorMessage = throwable.message ?: "Unknown error"
        val willExceedMaxRetry = event.retryCount + 1 >= maxRetries

        if (willExceedMaxRetry) {
            event.markAsFailedPermanently("Max retries exceeded: $errorMessage")
            logger.error(
                "Outbox event parked after max retries for a message-side failure and excluded from publishing; " +
                    "requeue it manually once fixed: eventId=${event.id}, error=$errorMessage"
            )
        } else {
            event.markAsFailed(errorMessage)
            logger.warn("Outbox event failed, will retry: eventId=${event.id}, " +
                "retryCount=${event.retryCount}, error=$errorMessage")
        }
        outboxMetrics.recordOutboxFailed(event.topic)
    }

    companion object {
        const val MAX_RETRIES = 3
    }
}
