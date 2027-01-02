package com.hoppingmall.order.order.service

import com.hoppingmall.common.config.SchedulingConfig
import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.repository.PendingStockConfirmation
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.StandardEnvironment
import org.springframework.dao.QueryTimeoutException
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import java.time.Duration
import java.time.LocalDateTime

@DisplayName("재고 확정을 기다리는 주문 지표의 등록과 값")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockConfirmationMetricsTest {

    private val meterRegistry = SimpleMeterRegistry()
    private val metrics = StockConfirmationMetrics(meterRegistry)

    @Test
    fun 나이는_새로_고치지_않아도_읽을_때마다_늘어난다() {
        metrics.update(1, LocalDateTime.now().minusSeconds(100))
        val before = age()

        Thread.sleep(1_100)

        assertThat(before).isBetween(100.0, 105.0)
        assertThat(age()).isGreaterThan(before)
    }

    @Test
    fun 다른_인스턴스의_시계가_앞서_있어도_나이는_음수가_아니다() {
        metrics.update(1, LocalDateTime.now().plusSeconds(30))

        assertThat(age()).isZero()
    }

    @Test
    fun 지표를_읽는_동안에는_DB에_묻지_않는다() {
        val repository = mock<SagaEventLogRepository>()
        StockConfirmationMetricsRefresher(repository, metrics)

        meterRegistry.meters.forEach { it.measure().forEach { measurement -> measurement.value } }

        verifyNoInteractions(repository)
    }

    @Test
    fun 새로_고침이_실패하면_전의_건수가_남고_나이는_계속_는다() {
        val repository = mock<SagaEventLogRepository>()
        whenever(repository.findPendingStockConfirmation())
            .thenReturn(pending(count = 3, oldestCreatedAt = LocalDateTime.now().minusSeconds(100)))
            .thenThrow(QueryTimeoutException("조회 실패"))
        val refresher = StockConfirmationMetricsRefresher(repository, metrics)
        refresher.refresh()
        val before = age()

        assertThatThrownBy { refresher.refresh() }.isInstanceOf(QueryTimeoutException::class.java)
        Thread.sleep(1_100)

        assertThat(count()).isEqualTo(3.0)
        assertThat(before).isBetween(100.0, 105.0)
        assertThat(age()).isGreaterThan(before)
    }

    @Test
    fun 한_번도_새로_고치지_못했으면_0이_아니라_NaN을_낸다() {
        val repository = mock<SagaEventLogRepository>()
        whenever(repository.findPendingStockConfirmation()).thenThrow(QueryTimeoutException("조회 실패"))

        assertThatThrownBy { StockConfirmationMetricsRefresher(repository, metrics).refresh() }
            .isInstanceOf(QueryTimeoutException::class.java)

        assertThat(count()).isNaN()
        assertThat(age()).isNaN()
    }

    @Test
    fun Prometheus에는_첫_새로_고침_전에_NaN으로_나간다() {
        val prometheusRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val prometheusMetrics = StockConfirmationMetrics(prometheusRegistry)

        assertThat(prometheusRegistry.scrape())
            .contains("order_stock_confirmation_pending_count NaN", "order_stock_confirmation_oldest_age_seconds NaN")

        prometheusMetrics.update(0, null)

        assertThat(prometheusRegistry.scrape())
            .contains("order_stock_confirmation_pending_count 0.0", "order_stock_confirmation_oldest_age_seconds 0.0")
    }

    @Test
    fun 새로_고침이_실패해도_다음_차례가_돌아_값을_채운다() {
        val repository = mock<SagaEventLogRepository>()
        whenever(repository.findPendingStockConfirmation())
            .thenThrow(QueryTimeoutException("조회 실패"))
            .thenReturn(pending(count = 2, oldestCreatedAt = LocalDateTime.now()))

        contextRunner(repository)
            .withUserConfiguration(SchedulingConfig::class.java)
            .withPropertyValues("order.stock-confirmation.metrics-interval-ms=20")
            .run { context ->
                val gauge = context.getBean(MeterRegistry::class.java).get("order.stock.confirmation.pending.count").gauge()
                val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
                while (gauge.value().isNaN() && System.nanoTime() < deadline) Thread.sleep(20)

                assertThat(gauge.value()).isEqualTo(2.0)
                verify(repository, atLeast(2)).findPendingStockConfirmation()
            }
    }

    @Test
    fun 설정이_없으면_10초마다_새로_고친다() {
        contextRunner(mock<SagaEventLogRepository>()).run { context ->
            val tasks = context.getBean(ScheduledTaskHolder::class.java).scheduledTasks.map { it.task }

            assertThat(tasks.filterIsInstance<FixedDelayTask>().map { it.intervalDuration }).containsExactly(Duration.ofSeconds(10))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 프로필과_상관없이_같은_빈을_등록한다(profile: String) {
        val environment = StandardEnvironment().apply { setActiveProfiles(profile) }
        val candidates = ClassPathScanningCandidateComponentProvider(true, environment)
            .findCandidateComponents("com.hoppingmall.order")
            .map { it.beanClassName }

        assertThat(candidates).contains(
            StockConfirmationMetrics::class.java.name, StockConfirmationMetricsRefresher::class.java.name
        )
    }

    private fun contextRunner(repository: SagaEventLogRepository) = ApplicationContextRunner()
        .withBean(SagaEventLogRepository::class.java, { repository })
        .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
        .withUserConfiguration(
            SchedulingTestConfig::class.java, StockConfirmationMetrics::class.java, StockConfirmationMetricsRefresher::class.java
        )

    private fun pending(count: Long, oldestCreatedAt: LocalDateTime?) = object : PendingStockConfirmation {
        override val pendingCount = count
        override val oldestCreatedAt = oldestCreatedAt
    }

    private fun count(): Double = meterRegistry.get("order.stock.confirmation.pending.count").gauge().value()

    private fun age(): Double = meterRegistry.get("order.stock.confirmation.oldest.age.seconds").gauge().value()

    @Configuration
    @EnableScheduling
    class SchedulingTestConfig
}
