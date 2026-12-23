package com.hoppingmall.outbox.scheduler

import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.scheduler.OutboxEventClaimer.ClaimExpiredException
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.stereotype.Component
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

@Component
class OutboxKafkaSender(
    private val kafkaTemplate: KafkaTemplate<String, Any>,
    private val claimer: OutboxEventClaimer
) {

    private val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java)
    private val maxClaimAgeMs: Long
        get() = claimer.maxClaimAgeMs()

    fun send(
        preparedEvents: List<Pair<OutboxEvent, Any>>,
        claimedAt: LocalDateTime,
        claimKind: String
    ): SendAttempt {
        val results = try {
            kafkaTemplate.executeInTransaction { template ->
                claimer.ensureClaimFresh(claimedAt)
                val futures = preparedEvents.map { (event, avroRecord) ->
                    event to template.send(event.topic, event.partitionKey ?: "", avroRecord)
                }
                val sent = futures.map { (event, future) ->
                    event to future.get(10, TimeUnit.SECONDS)
                }
                claimer.ensureClaimFresh(claimedAt)
                sent
            } ?: return unconfirmed(preparedEvents)
        } catch (e: ClaimExpiredException) {
            logger.warn(
                "Outbox $claimKind claim expired after ${e.ageMs}ms (limit ${maxClaimAgeMs}ms); " +
                    "aborted Kafka transaction and released ${preparedEvents.size} events to PENDING: " +
                    "ids=${preparedEvents.map { it.first.id }}"
            )
            return SendAttempt.Unsent
        } catch (e: Exception) {
            logger.error("Outbox publish failed for ${preparedEvents.size} events: ids=${preparedEvents.map { it.first.id }}", e)
            return SendAttempt.Failed(e, OutboxFailureClassifier.classify(e))
        }
        return SendAttempt.Sent(results)
    }

    private fun unconfirmed(preparedEvents: List<Pair<OutboxEvent, Any>>): SendAttempt {
        logger.error(
            "Outbox Kafka transaction returned no result, so whether it committed is unknown; " +
                "left ${preparedEvents.size} events RETRYING for stale recovery: ids=${preparedEvents.map { it.first.id }}"
        )
        return SendAttempt.Unconfirmed
    }

    sealed interface SendAttempt {
        class Sent(val results: List<Pair<OutboxEvent, SendResult<String, Any>>>) : SendAttempt
        class Failed(val failure: Exception, val side: OutboxFailureClassifier.Side) : SendAttempt
        object Unsent : SendAttempt
        object Unconfirmed : SendAttempt
    }
}
