package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.PaymentReturnMetrics
import com.hoppingmall.order.order.domain.repository.PaymentReturnRepository
import com.hoppingmall.order.port.PaymentCommandPort
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.config.CronTask
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import java.time.Duration

@DisplayName("취소된 주문의 결제 반환 스케줄 등록")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentReturnRegistrationTest {

    @Test
    fun 설정이_없으면_10초마다_요청하고_매일_03시50분에_정리한다() {
        ApplicationContextRunner()
            .withBean(PaymentReturnRepository::class.java, { mock<PaymentReturnRepository>() })
            .withBean(PaymentCommandPort::class.java, { mock<PaymentCommandPort>() })
            .withBean(MeterRegistry::class.java, { SimpleMeterRegistry() })
            .withUserConfiguration(SchedulingTestConfig::class.java, PaymentReturnMetrics::class.java, PaymentReturnScheduler::class.java)
            .run { context ->
                val tasks = context.getBean(ScheduledTaskHolder::class.java).scheduledTasks.map { it.task }

                assertThat(tasks.filterIsInstance<FixedDelayTask>().map { it.intervalDuration }).containsExactly(Duration.ofSeconds(10))
                assertThat(tasks.filterIsInstance<CronTask>().map { it.expression }).containsExactly("0 50 3 * * ?")
            }
    }

    @Configuration
    @EnableScheduling
    class SchedulingTestConfig
}
