package com.hoppingmall.common.config

import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import jakarta.annotation.PostConstruct
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Configuration
import java.time.Duration

@Configuration
@ConditionalOnClass(MeterRegistry::class)
class MetricsConfig(
    private val registry: MeterRegistry
) {
    @PostConstruct
    fun bindMetrics() {
        registry.config().meterFilter(HttpLatencyBuckets)
        JvmMemoryMetrics().bindTo(registry)
        JvmGcMetrics().bindTo(registry)
        JvmThreadMetrics().bindTo(registry)
        ClassLoaderMetrics().bindTo(registry)
        ProcessorMetrics().bindTo(registry)
    }

    private object HttpLatencyBuckets : MeterFilter {
        private val BUCKETS = listOf(50L, 100, 200, 300, 500, 1_000, 2_000, 3_000, 5_000, 10_000, 30_000)
            .map { Duration.ofMillis(it).toNanos().toDouble() }
            .toDoubleArray()

        override fun configure(id: Meter.Id, config: DistributionStatisticConfig): DistributionStatisticConfig =
            if (id.name == "http.server.requests") {
                DistributionStatisticConfig.builder().serviceLevelObjectives(*BUCKETS).build().merge(config)
            } else {
                config
            }
    }
}
