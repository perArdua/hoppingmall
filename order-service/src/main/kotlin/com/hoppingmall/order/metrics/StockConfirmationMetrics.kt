package com.hoppingmall.order.metrics

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class StockConfirmationMetrics(meterRegistry: MeterRegistry) {

    @Volatile
    private var pendingCount: Long = 0

    @Volatile
    private var oldestCreatedAt: LocalDateTime? = null

    init {
        Gauge.builder("order.stock.confirmation.pending.count") { pendingCount.toDouble() }
            .description("Paid orders whose stock has not been confirmed yet")
            .register(meterRegistry)
        Gauge.builder("order.stock.confirmation.oldest.age.seconds") { oldestAgeSeconds() }
            .description("Age of the oldest paid order whose stock has not been confirmed yet")
            .register(meterRegistry)
    }

    fun update(pendingCount: Long, oldestCreatedAt: LocalDateTime?) {
        this.pendingCount = pendingCount
        this.oldestCreatedAt = oldestCreatedAt
    }

    private fun oldestAgeSeconds(): Double =
        oldestCreatedAt?.let { maxOf(Duration.between(it, LocalDateTime.now()).toSeconds(), 0).toDouble() } ?: 0.0
}
