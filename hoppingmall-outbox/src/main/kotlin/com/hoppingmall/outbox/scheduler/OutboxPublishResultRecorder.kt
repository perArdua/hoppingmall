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

    @Value("\${outbox.publish.unknown-type-max-deferrals:10}")
    private var unknownTypeMaxDeferrals: Int = 10

    @PostConstruct
    fun verifySettings() {
        check(conversionRetryWaitMs > 0) {
            "Outbox publisher cannot start: outbox.publish.conversion-retry-wait-ms must be positive but was " +
                "$conversionRetryWaitMs; without a wait a full batch of events this instance cannot convert " +
                "would be claimed again without end"
        }
        check(unknownTypeMaxDeferrals >= 1) {
            "Outbox publisher cannot start: outbox.publish.unknown-type-max-deferrals must be at least 1 but was " +
                "$unknownTypeMaxDeferrals; below 1 an event is parked the first time an instance without its schema claims it"
        }
    }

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

    fun deferOrParkUnknownTypes(events: List<OutboxEvent>, claimedAt: LocalDateTime) {
        val (exhausted, deferrable) = events.partition { it.deferralCount >= unknownTypeMaxDeferrals }
        deferUnknownTypes(deferrable, claimedAt)
        parkUnknownTypes(exhausted, claimedAt)
    }

    private fun deferUnknownTypes(events: List<OutboxEvent>, claimedAt: LocalDateTime) {
        if (events.isEmpty()) return
        val deferred = outboxEventRepository.deferClaimedEvents(
            ids = events.mapNotNull { it.id },
            pendingStatus = OutboxStatus.PENDING.name,
            nextAttemptAt = nextAttemptAt(claimedAt),
            updatedAt = LocalDateTime.now(),
            claimedStatus = OutboxStatus.RETRYING.name,
            claimedAt = claimedAt
        )
        outboxMetrics.recordOutboxDeferred(deferred)
        logger.warn(
            "Outbox deferred $deferred of ${events.size} claimed events whose type this instance cannot convert, " +
                "without using a retry; next attempt after ${conversionRetryWaitMs}ms, parked after " +
                "$unknownTypeMaxDeferrals deferrals: ${describe(events)}${reclaimedNote(deferred, events.size, claimedAt)}"
        )
    }

    private fun parkUnknownTypes(events: List<OutboxEvent>, claimedAt: LocalDateTime) {
        if (events.isEmpty()) return
        val now = LocalDateTime.now()
        var parked = 0
        events.groupBy { it.topic }.forEach { (topic, sameTopic) ->
            val updated = outboxEventRepository.parkClaimedEvents(
                ids = sameTopic.mapNotNull { it.id },
                failedStatus = OutboxStatus.FAILED.name,
                processedAt = now,
                updatedAt = now,
                claimedStatus = OutboxStatus.RETRYING.name,
                claimedAt = claimedAt
            )
            repeat(updated) { outboxMetrics.recordOutboxFailed(topic) }
            parked += updated
        }
        logger.error(
            "Outbox parked $parked of ${events.size} claimed events and excluded them from publishing: no instance " +
                "that claimed them in at least $unknownTypeMaxDeferrals deferrals could convert their type; deploy a " +
                "version that knows the type or correct the type name, then requeue them: " +
                "${describe(events)}${reclaimedNote(parked, events.size, claimedAt)}"
        )
    }

    private fun describe(events: List<OutboxEvent>): String =
        "types=${events.groupingBy { it.eventType }.eachCount()}, ids=${events.take(LOGGED_ID_SAMPLE).map { it.id }}"

    private fun reclaimedNote(applied: Int, claimed: Int, claimedAt: LocalDateTime): String =
        if (applied < claimed) "; the rest were re-claimed after claim at $claimedAt" else ""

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
        private const val LOGGED_ID_SAMPLE = 5
    }
}
