package com.hoppingmall.outbox.scheduler

import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.common.event.UnknownEventTypeException
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.repository.OutboxEventRepository
import com.hoppingmall.outbox.scheduler.OutboxClaimedEventDeliverer.PublishOutcome
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Service
class OutboxEventPublisher(
    private val outboxEventRepository: OutboxEventRepository,
    private val avroEventConverter: AvroEventConverter,
    transactionManager: PlatformTransactionManager,
    private val brokerBackoff: OutboxBrokerBackoff,
    private val startupCheck: OutboxPublisherStartupCheck,
    private val resultRecorder: OutboxPublishResultRecorder,
    private val claimer: OutboxEventClaimer,
    private val eventDeliverer: OutboxClaimedEventDeliverer
) {

    private val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java)
    private val transactionTemplate = TransactionTemplate(transactionManager)
    private val batchLock = ReentrantLock()

    @Value("\${outbox.maintenance.stale-threshold-ms:600000}")
    private var staleThresholdMs: Long = 600_000

    @PostConstruct
    fun configureClaimMode() {
        startupCheck.verify()
    }

    fun warnIfClaimAgeExceedsStaleWindow() {
        startupCheck.warnIfClaimAgeExceedsStaleWindow()
    }

    @Scheduled(fixedDelayString = "\${outbox.publish.interval-ms:5000}")
    fun publishPendingEvents() = batchLock.withLock {
        if (brokerBackoff.isBackingOff()) return@withLock
        while (!Thread.currentThread().isInterrupted) {
            val outcome = publishLockedBatch()
            if (outcome.locked < BATCH_LIMIT || outcome.halted) break
        }
    }

    private fun publishLockedBatch(): BatchOutcome {
        val claim = claimer.claimLockedBatch()
        if (claim.ids.isEmpty()) return BatchOutcome(locked = 0, halted = false)

        val claimedEvents = transactionTemplate.execute {
            outboxEventRepository.findAllById(claim.ids)
        }.orEmpty()
            .filter { !it.processed && it.status == OutboxStatus.RETRYING }
            .sortedBy { it.createdAt }

        val preparedEvents = prepareEvents(claimedEvents, claim.claimedAt)
        val outcome = eventDeliverer.publishClaimed(preparedEvents, claim.claimedAt)
        return BatchOutcome(locked = claim.ids.size, halted = outcome != PublishOutcome.PUBLISHED)
    }

    private fun prepareEvents(
        events: List<OutboxEvent>,
        claimedAt: LocalDateTime
    ): List<Pair<OutboxEvent, Any>> {
        val preparedEvents = mutableListOf<Pair<OutboxEvent, Any>>()
        val deferredEvents = mutableListOf<OutboxEvent>()
        events.forEach { event ->
            try {
                val avroRecord = avroEventConverter.convertJsonToAvro(event.eventType, event.eventData)
                preparedEvents.add(event to avroRecord)
            } catch (e: UnknownEventTypeException) {
                val deferred = transactionTemplate.execute {
                    resultRecorder.deferUnknownType(event, claimedAt)
                }
                if (deferred == true) deferredEvents.add(event)
            } catch (e: Exception) {
                logger.error("Failed to convert outbox event to Avro: ${event.id}", e)
                transactionTemplate.executeWithoutResult {
                    resultRecorder.recordConversionFailure(event, e, claimedAt)
                }
            }
        }
        reportDeferred(deferredEvents, claimedAt)
        return preparedEvents
    }

    private fun reportDeferred(deferredEvents: List<OutboxEvent>, claimedAt: LocalDateTime) {
        if (deferredEvents.isEmpty()) return
        logger.warn(
            "Outbox deferred ${deferredEvents.size} events whose type this instance cannot convert, " +
                "without using a retry; next attempt after ${resultRecorder.conversionRetryWaitMs()}ms: " +
                "types=${deferredEvents.groupingBy { it.eventType }.eachCount()}, " +
                "ids=${deferredEvents.take(DEFERRED_ID_SAMPLE).map { it.id }}"
        )
        val overdueBefore = claimedAt.minus(Duration.ofMillis(staleThresholdMs))
        val overdueEvents = deferredEvents.filter { it.createdAt.isBefore(overdueBefore) }
        if (overdueEvents.isEmpty()) return
        val oldest = overdueEvents.first()
        logger.error(
            "Outbox event types ${overdueEvents.map { it.eventType }.distinct()} have waited longer than " +
                "${staleThresholdMs}ms and no running instance has converted them; deploy a version that knows " +
                "the type or correct the type name: oldest eventId=${oldest.id}, createdAt=${oldest.createdAt}"
        )
    }

    fun isBrokerBackingOff(): Boolean = brokerBackoff.isBackingOff()

    fun staleClaimTimestamp(): LocalDateTime = claimer.claimTimestamp()

    fun publishEvent(eventId: Long, claimedAt: LocalDateTime) {
        val event = transactionTemplate.execute {
            outboxEventRepository.findByIdOrNull(eventId)
        } ?: return

        if (event.processed || event.status != OutboxStatus.RETRYING) {
            return
        }

        eventDeliverer.publishPrepared(prepareEvents(listOf(event), claimedAt), claimedAt, STALE_CLAIM)
    }

    private data class BatchOutcome(val locked: Int, val halted: Boolean)

    companion object {
        private const val BATCH_LIMIT = OutboxEventClaimer.BATCH_LIMIT
        private const val STALE_CLAIM = "stale"
        private const val DEFERRED_ID_SAMPLE = 5
    }
}
