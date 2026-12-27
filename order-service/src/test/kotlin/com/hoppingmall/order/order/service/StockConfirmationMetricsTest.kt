package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.StandardEnvironment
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
    fun 설정이_없으면_10초마다_새로_고친다() {
        ApplicationContextRunner()
            .withBean(SagaEventLogRepository::class.java, { mock<SagaEventLogRepository>() })
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withUserConfiguration(
                SchedulingTestConfig::class.java, StockConfirmationMetrics::class.java, StockConfirmationMetricsRefresher::class.java
            )
            .run { context ->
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

    private fun age(): Double = meterRegistry.get("order.stock.confirmation.oldest.age.seconds").gauge().value()

    @Configuration
    @EnableScheduling
    class SchedulingTestConfig
}
