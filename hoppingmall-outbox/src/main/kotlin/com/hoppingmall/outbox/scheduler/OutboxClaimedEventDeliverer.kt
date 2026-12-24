package com.hoppingmall.outbox.scheduler

import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.scheduler.OutboxKafkaSender.SendAttempt
import org.slf4j.LoggerFactory
import org.springframework.kafka.support.SendResult
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime

@Component
class OutboxClaimedEventDeliverer(
    transactionManager: PlatformTransactionManager,
    private val brokerBackoff: OutboxBrokerBackoff,
    private val resultRecorder: OutboxPublishResultRecorder,
    private val claimer: OutboxEventClaimer,
    private val kafkaSender: OutboxKafkaSender
) {

    private val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java)
    private val transactionTemplate = TransactionTemplate(transactionManager)

    fun publishClaimed(preparedEvents: List<Pair<OutboxEvent, Any>>, claimedAt: LocalDateTime): PublishOutcome =
        if (brokerBackoff.shouldIsolateEvents()) {
            publishIsolated(preparedEvents, claimedAt)
        } else {
            publishPrepared(preparedEvents, claimedAt, BATCH_CLAIM)
        }

    fun publishPrepared(
        preparedEvents: List<Pair<OutboxEvent, Any>>,
        claimedAt: LocalDateTime,
        claimKind: String
    ): PublishOutcome {
        if (preparedEvents.isEmpty()) return PublishOutcome.PUBLISHED
        return when (val attempt = kafkaSender.send(preparedEvents, claimedAt, claimKind)) {
            is SendAttempt.Sent -> {
                markPublished(attempt.results, claimedAt)
                PublishOutcome.PUBLISHED
            }
            is SendAttempt.Failed -> handleSendFailure(preparedEvents, attempt, claimedAt, claimKind)
            SendAttempt.Unsent -> {
                claimer.releaseClaims(preparedEvents.map { it.first }, claimedAt)
                PublishOutcome.LEFT_CLAIMED
            }
            SendAttempt.Unconfirmed -> PublishOutcome.LEFT_CLAIMED
        }
    }

    private fun markPublished(results: List<Pair<OutboxEvent, SendResult<String, Any>>>, claimedAt: LocalDateTime) {
        brokerBackoff.recordSuccess()
        transactionTemplate.executeWithoutResult {
            resultRecorder.markClaimedPublished(results, claimedAt)
        }
    }

    private fun handleSendFailure(
        preparedEvents: List<Pair<OutboxEvent, Any>>,
        attempt: SendAttempt.Failed,
        claimedAt: LocalDateTime,
        claimKind: String
    ): PublishOutcome {
        val events = preparedEvents.map { it.first }
        if (claimer.claimExpired(claimedAt)) {
            logger.warn(
                "Outbox $claimKind claim expired before failure handling (limit ${claimer.maxClaimAgeMs()}ms); " +
                    "released ${events.size} events to PENDING without using a retry: ids=${events.map { it.id }}"
            )
            if (attempt.side == OutboxFailureClassifier.Side.MESSAGE) {
                claimer.releaseClaims(events, claimedAt)
            } else {
                releaseAfterBrokerFailure(events, attempt.failure, claimedAt)
            }
            return PublishOutcome.LEFT_CLAIMED
        }
        if (attempt.side == OutboxFailureClassifier.Side.BROKER) {
            return releaseAfterBrokerFailure(events, attempt.failure, claimedAt)
        }
        if (events.size == 1) {
            transactionTemplate.executeWithoutResult {
                resultRecorder.recordFailure(events.single(), attempt.failure, claimedAt)
            }
            return PublishOutcome.MESSAGE_FAILED
        }
        logger.warn(
            "Outbox batch of ${events.size} events was rejected for a message-side reason; " +
                "publishing them one by one so only the rejected events use a retry"
        )
        return publishOneByOne(preparedEvents, claimedAt, claimKind)
    }

    private fun releaseAfterBrokerFailure(
        events: List<OutboxEvent>,
        failure: Exception,
        claimedAt: LocalDateTime
    ): PublishOutcome {
        try {
            claimer.releaseClaims(events, claimedAt)
        } finally {
            backOffAfterBrokerFailure(failure, events)
        }
        return PublishOutcome.BROKER_FAILED
    }

    private fun publishOneByOne(
        preparedEvents: List<Pair<OutboxEvent, Any>>,
        claimedAt: LocalDateTime,
        claimKind: String
    ): PublishOutcome {
        var outcome = PublishOutcome.PUBLISHED
        val failedKeys = mutableSetOf<String>()
        val heldBack = mutableListOf<OutboxEvent>()
        preparedEvents.forEachIndexed { index, prepared ->
            if (claimer.claimExpired(claimedAt)) {
                val remaining = heldBack + preparedEvents.drop(index).map { it.first }
                logger.warn(
                    "Outbox one-by-one publishing ran out of time; released ${remaining.size} events to PENDING " +
                        "without using a retry: ids=${remaining.map { it.id }}"
                )
                claimer.releaseClaims(remaining, claimedAt)
                return PublishOutcome.LEFT_CLAIMED
            }
            val key = orderingKey(prepared.first)
            if (key in failedKeys) {
                heldBack.add(prepared.first)
                return@forEachIndexed
            }
            when (publishPrepared(listOf(prepared), claimedAt, claimKind)) {
                PublishOutcome.PUBLISHED -> Unit
                PublishOutcome.MESSAGE_FAILED -> {
                    outcome = PublishOutcome.MESSAGE_FAILED
                    failedKeys.add(key)
                }
                PublishOutcome.BROKER_FAILED -> {
                    claimer.releaseClaims(heldBack + preparedEvents.drop(index + 1).map { it.first }, claimedAt)
                    return PublishOutcome.BROKER_FAILED
                }
                PublishOutcome.LEFT_CLAIMED -> {
                    claimer.releaseClaims(heldBack + preparedEvents.drop(index + 1).map { it.first }, claimedAt)
                    return PublishOutcome.LEFT_CLAIMED
                }
            }
        }
        releaseHeldBack(heldBack, claimedAt)
        return outcome
    }

    private fun publishIsolated(
        preparedEvents: List<Pair<OutboxEvent, Any>>,
        claimedAt: LocalDateTime
    ): PublishOutcome {
        if (preparedEvents.isEmpty()) return PublishOutcome.PUBLISHED
        val head = preparedEvents.first()
        val headEvent = head.first
        val (sameKeyAsHead, others) = preparedEvents.drop(1).partition { orderingKey(it.first) == orderingKey(headEvent) }
        val allEvents = preparedEvents.map { it.first }
        logger.warn(
            "Outbox broker-side failures repeated; sending the oldest event ${headEvent.id} alone " +
                "before the other ${preparedEvents.size - 1} events"
        )
        val headFailure = when (val headAttempt = kafkaSender.send(listOf(head), claimedAt, BATCH_CLAIM)) {
            is SendAttempt.Sent -> {
                markPublished(headAttempt.results, claimedAt)
                brokerBackoff.forgetIsolatedHeadFailure()
                return publishPrepared(preparedEvents.drop(1), claimedAt, BATCH_CLAIM)
            }
            SendAttempt.Unsent -> {
                claimer.releaseClaims(allEvents, claimedAt)
                return PublishOutcome.LEFT_CLAIMED
            }
            SendAttempt.Unconfirmed -> {
                claimer.releaseClaims(allEvents.drop(1), claimedAt)
                return PublishOutcome.LEFT_CLAIMED
            }
            is SendAttempt.Failed -> headAttempt
        }
        if (headFailure.side == OutboxFailureClassifier.Side.MESSAGE) {
            brokerBackoff.forgetIsolatedHeadFailure()
            val headOutcome = handleSendFailure(listOf(head), headFailure, claimedAt, BATCH_CLAIM)
            if (headOutcome == PublishOutcome.LEFT_CLAIMED || claimer.claimExpired(claimedAt)) {
                claimer.releaseClaims(allEvents.drop(1), claimedAt)
                return PublishOutcome.LEFT_CLAIMED
            }
            releaseHeldBack(sameKeyAsHead.map { it.first }, claimedAt)
            publishPrepared(others, claimedAt, BATCH_CLAIM)
            return PublishOutcome.MESSAGE_FAILED
        }
        if (others.isEmpty() || claimer.claimExpired(claimedAt)) {
            brokerBackoff.forgetIsolatedHeadFailure()
            return releaseAfterBrokerFailure(allEvents, headFailure.failure, claimedAt)
        }
        return when (val restAttempt = kafkaSender.send(others, claimedAt, BATCH_CLAIM)) {
            is SendAttempt.Sent -> {
                markPublished(restAttempt.results, claimedAt)
                handleSuspectHead(headEvent, headFailure.failure, claimedAt)
                releaseHeldBack(sameKeyAsHead.map { it.first }, claimedAt)
                PublishOutcome.MESSAGE_FAILED
            }
            is SendAttempt.Failed -> {
                if (restAttempt.side == OutboxFailureClassifier.Side.BROKER) {
                    brokerBackoff.forgetIsolatedHeadFailure()
                    releaseAfterBrokerFailure(allEvents, restAttempt.failure, claimedAt)
                } else {
                    claimer.releaseClaims(listOf(headEvent) + sameKeyAsHead.map { it.first }, claimedAt)
                    handleSendFailure(others, restAttempt, claimedAt, BATCH_CLAIM)
                }
            }
            SendAttempt.Unsent -> {
                claimer.releaseClaims(allEvents, claimedAt)
                PublishOutcome.LEFT_CLAIMED
            }
            SendAttempt.Unconfirmed -> {
                claimer.releaseClaims(listOf(headEvent) + sameKeyAsHead.map { it.first }, claimedAt)
                PublishOutcome.LEFT_CLAIMED
            }
        }
    }

    private fun handleSuspectHead(headEvent: OutboxEvent, failure: Exception, claimedAt: LocalDateTime) {
        if (brokerBackoff.recordIsolatedHeadFailure(headEvent.id)) {
            logger.warn(
                "Outbox event ${headEvent.id} failed alone in two isolated rounds in a row while the rest published; " +
                    "charging it a retry"
            )
            transactionTemplate.executeWithoutResult { resultRecorder.recordFailure(headEvent, failure, claimedAt) }
        } else {
            logger.warn(
                "Outbox event ${headEvent.id} failed alone while the rest published; released it without using a retry " +
                    "and will charge it if it fails alone again in the next isolated round"
            )
            claimer.releaseClaims(listOf(headEvent), claimedAt)
        }
    }

    private fun releaseHeldBack(events: List<OutboxEvent>, claimedAt: LocalDateTime) {
        if (events.isEmpty()) return
        logger.info(
            "Outbox held back ${events.size} events that share a key with a failed event to keep per-key order: " +
                "ids=${events.map { it.id }}"
        )
        claimer.releaseClaims(events, claimedAt)
    }

    private fun orderingKey(event: OutboxEvent): String =
        event.partitionKey ?: "${event.aggregateType}:${event.aggregateId}"

    private fun backOffAfterBrokerFailure(failure: Exception, events: List<OutboxEvent>) {
        val pause = brokerBackoff.recordFailure()
        logger.warn(
            "Outbox publishing paused for ${pause.delayMs}ms after a broker-side failure; " +
                "events go back to PENDING without using a retry: ${failure.message}"
        )
        if (pause.longBackoffAlert) {
            logger.error(
                "Outbox publishing has been backing off for ${pause.streakMs}ms after " +
                    "${pause.consecutiveFailures} consecutive broker-side failures; " +
                    "first claimed event id=${events.firstOrNull()?.id}: ${failure.message}"
            )
        }
    }

    enum class PublishOutcome { PUBLISHED, MESSAGE_FAILED, BROKER_FAILED, LEFT_CLAIMED }

    companion object {
        private const val BATCH_CLAIM = "batch"
    }
}
