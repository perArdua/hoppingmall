package com.hoppingmall.outbox.scheduler

import org.apache.kafka.clients.producer.ProducerConfig
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.core.ProducerFactory
import org.springframework.stereotype.Component

@Component
class OutboxPublisherStartupCheck(
    private val kafkaTemplate: KafkaTemplate<String, Any>,
    private val claimer: OutboxEventClaimer
) {

    private val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java)
    private val maxClaimAgeMs: Long
        get() = claimer.maxClaimAgeMs()

    @Value("\${outbox.maintenance.stale-threshold-ms:600000}")
    private var staleThresholdMs: Long = 600_000

    @Value("\${outbox.publish.broker-tx-cleanup-ms:10000}")
    private var brokerTxCleanupMs: Long = 10_000

    fun warnIfClaimAgeExceedsStaleWindow() {
        val transactionTimeoutMs = producerTransactionTimeoutMs()
        if (maxClaimAgeMs + transactionTimeoutMs + brokerTxCleanupMs < staleThresholdMs) return
        logger.warn(
            "Outbox claim age guard cannot rule out duplicate publish: " +
                "outbox.publish.max-claim-age-ms($maxClaimAgeMs) + transaction.timeout.ms($transactionTimeoutMs) " +
                "+ outbox.publish.broker-tx-cleanup-ms($brokerTxCleanupMs) " +
                "is not less than outbox.maintenance.stale-threshold-ms($staleThresholdMs)"
        )
    }

    private fun producerTransactionTimeoutMs(): Long {
        val producerFactory: ProducerFactory<String, Any>? = kafkaTemplate.producerFactory
        return producerFactory?.configurationProperties
            ?.get(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG)
            ?.toString()
            ?.toLongOrNull()
            ?: ProducerConfig.configDef().defaultValues()
                .getValue(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG)
                .toString()
                .toLong()
    }
}
