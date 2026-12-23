package com.hoppingmall.dlq.metrics

import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.io.File

@DisplayName("DLQ 지표가 Prometheus로 나가는 이름")
@DisplayNameGeneration(ReplaceUnderscores::class)
class DefaultDLQMetricsPrometheusNameTest {

    private val prometheusRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    private val defaultDLQMetrics = DefaultDLQMetrics(prometheusRegistry)
    private val dlqSeriesName = Regex("""\bdlq_\w+""")

    @Test
    fun 대시보드와_경보가_조회하는_이름으로_나간다() {
        defaultDLQMetrics.recordDlqSaved("payment")
        defaultDLQMetrics.recordDlqRetrySuccess()
        defaultDLQMetrics.recordDlqRetryFailed()

        assertThat(exportedSamples()).containsExactlyInAnyOrder(
            "dlq_message_saved_count_total 1.0",
            "dlq_retry_success_count_total 1.0",
            "dlq_retry_failed_count_total 1.0"
        )
    }

    @Test
    fun 한_번도_기록하지_않아도_세_이름이_0으로_나간다() {
        assertThat(exportedSamples()).containsExactlyInAnyOrder(
            "dlq_message_saved_count_total 0.0",
            "dlq_retry_success_count_total 0.0",
            "dlq_retry_failed_count_total 0.0"
        )
    }

    @Test
    fun 저장소의_대시보드와_경보가_조회하는_DLQ_지표는_모두_내보내는_이름이다() {
        val grafanaDirectory = File("../docker/grafana").absoluteFile.normalize()
        val queriedNames = grafanaDirectory.walkTopDown()
            .filter { it.isFile }
            .flatMap { file -> dlqSeriesName.findAll(file.readText()).map { it.value } }
            .toSet()

        assertThat(queriedNames)
            .describedAs("%s 아래 파일에서 찾은 DLQ 지표 이름", grafanaDirectory)
            .isNotEmpty()
        assertThat(exportedSamples().map { it.substringBefore(' ') }).containsAll(queriedNames)
    }

    private fun exportedSamples(): List<String> =
        prometheusRegistry.scrape().lines().filter { it.isNotBlank() && !it.startsWith("#") }
}
