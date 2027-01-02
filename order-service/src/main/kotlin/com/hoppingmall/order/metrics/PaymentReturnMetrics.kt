package com.hoppingmall.order.metrics

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class PaymentReturnMetrics(meterRegistry: MeterRegistry) {

    @Volatile
    private var pendingCount: Long = 0

    @Volatile
    private var oldestCreatedAt: LocalDateTime? = null

    init {
        Gauge.builder("order.payment.return.pending.count") { pendingCount.toDouble() }
            .description("Cancelled orders whose payment has not been cancelled yet")
            .register(meterRegistry)
        Gauge.builder("order.payment.return.oldest.age.seconds") { oldestAgeSeconds() }
            .description("Age of the oldest cancelled order whose payment has not been cancelled yet")
            .register(meterRegistry)
    }

    fun update(pendingCount: Long, oldestCreatedAt: LocalDateTime?) {
        this.pendingCount = pendingCount
        this.oldestCreatedAt = oldestCreatedAt
    }

    private fun oldestAgeSeconds(): Double =
        oldestCreatedAt?.let { Duration.between(it, LocalDateTime.now()).toSeconds().toDouble() } ?: 0.0
}
