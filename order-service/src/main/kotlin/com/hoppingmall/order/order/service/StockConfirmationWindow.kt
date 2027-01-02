package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class StockConfirmationWindow(
    private val sagaEventLogRepository: SagaEventLogRepository,
    @Value("\${saga.timeout-ms:300000}") private val sagaTimeoutMs: Long,
    @Value("\${saga.timeout-scan-interval-ms:60000}") private val scanIntervalMs: Long
) {

    fun retryAfterSecondsIfOpen(orderId: Long): Long? =
        sagaEventLogRepository.findOpenPaymentCompletedAt(orderId)?.let { retryAfterSeconds(it, LocalDateTime.now()) }

    internal fun retryAfterSeconds(openedAt: LocalDateTime, now: LocalDateTime): Long {
        val elapsedMs = Duration.between(openedAt, now).toMillis()
        val untilTimeoutHandledMs = sagaTimeoutMs + scanIntervalMs - elapsedMs
        val waitMs = if (untilTimeoutHandledMs > 0) minOf(elapsedMs, untilTimeoutHandledMs) else scanIntervalMs
        return maxOf((waitMs + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND, 1)
    }

    companion object {
        private const val MILLIS_PER_SECOND = 1000L
    }
}
