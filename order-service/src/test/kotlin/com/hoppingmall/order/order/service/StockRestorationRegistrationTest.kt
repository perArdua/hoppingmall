package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockRestorationMetrics
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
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
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.StandardEnvironment
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.config.CronTask
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import java.time.Duration

@DisplayName("재고 복원 빈과 스케줄 등록")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockRestorationRegistrationTest {

    private val contextRunner = ApplicationContextRunner()
        .withBean(StockRestorationRepository::class.java, { mock<StockRestorationRepository>() })
        .withBean(StockRestorationDelivery::class.java, { mock<StockRestorationDelivery>() })
        .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
        .withUserConfiguration(
            SchedulingTestConfig::class.java, StockRestorationMetrics::class.java, StockRestorationScheduler::class.java
        )

    @Test
    fun 설정이_없으면_10초마다_보내고_매일_03시40분에_정리한다() {
        contextRunner.run { context ->
            val tasks = context.getBean(ScheduledTaskHolder::class.java).scheduledTasks.map { it.task }

            assertThat(tasks.filterIsInstance<FixedDelayTask>().map { it.intervalDuration }).containsExactly(Duration.ofSeconds(10))
            assertThat(tasks.filterIsInstance<CronTask>().map { it.expression }).containsExactly("0 40 3 * * ?")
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
            StockRestorationRecorder::class.java.name,
            StockRestorationDelivery::class.java.name,
            StockRestorationScheduler::class.java.name,
            StockRestorationMetrics::class.java.name
        )
    }

    @Configuration
    @EnableScheduling
    class SchedulingTestConfig
}
