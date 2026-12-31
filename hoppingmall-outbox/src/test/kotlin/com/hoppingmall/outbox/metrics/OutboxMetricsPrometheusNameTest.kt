package com.hoppingmall.outbox.metrics

import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock

@DisplayName("발행 경보가 조회하는 아웃박스 지표의 이름")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OutboxMetricsPrometheusNameTest {

    private val prometheusRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val outboxMetrics = OutboxMetrics(prometheusRegistry, mock())

    @Test
    fun 한_번도_기록하지_않아도_이름표_없이_0으로_나간다() {
        assertThat(exportedSamples()).contains(
            "outbox_broker_failure_count_total 0.0",
            "outbox_event_published_count_total 0.0",
            "outbox_event_failed_count_total 0.0"
        )
    }

    @Test
    fun 브로커_쪽_실패는_메시지_쪽_실패와_따로_세어_나간다() {
        outboxMetrics.recordBrokerFailure()
        outboxMetrics.recordOutboxPublished("payment")

        assertThat(exportedSamples()).contains(
            "outbox_broker_failure_count_total 1.0",
            "outbox_event_published_count_total 1.0",
            "outbox_event_failed_count_total 0.0"
        )
    }

    private fun exportedSamples(): List<String> =
        prometheusRegistry.scrape().lines().filter { it.isNotBlank() && !it.startsWith("#") }
}
