package com.hoppingmall.product.statistics.service

import com.hoppingmall.common.time.ServiceTimeZone
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.service.BucketStockService
import com.hoppingmall.product.product.domain.repository.ProductStatisticsRepository
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import com.hoppingmall.product.statistics.port.CartItemQueryPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.scheduling.config.CronTask
import org.springframework.scheduling.support.SimpleTriggerContext
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

@DisplayName("일별 통계 마감 cron 설정")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class DailyStatisticsCloseCronTest {

    private val originalTimeZone: TimeZone = TimeZone.getDefault()

    @AfterEach
    fun restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone)
    }

    @Configuration
    @EnableScheduling
    class SchedulingConfig

    private val contextRunner = ApplicationContextRunner()
        .withBean(ProductStatisticsRepository::class.java, { mock<ProductStatisticsRepository>() })
        .withBean(CartItemQueryPort::class.java, { mock<CartItemQueryPort>() })
        .withBean(InventoryRepository::class.java, { mock<InventoryRepository>() })
        .withBean(BucketStockService::class.java, { mock<BucketStockService>() })
        .withBean(ProductStatisticsCommandService::class.java, { mock<ProductStatisticsCommandService>() })
        .withBean(TransactionTemplate::class.java, { mock<TransactionTemplate>() })
        .withBean(TaskScheduler::class.java, { mock<TaskScheduler>() })
        .withUserConfiguration(SchedulingConfig::class.java, ProductStatisticsScheduler::class.java)

    @Test
    fun 설정이_없으면_자정에_마감한다() {
        contextRunner.run { context ->
            assertThat(cronExpressions(context.getBean(ScheduledAnnotationBeanPostProcessor::class.java))).containsExactly("0 0 0 * * *")
        }
    }

    @Test
    fun 설정한_cron으로_마감_시각을_바꾼다() {
        contextRunner.withPropertyValues("product.statistics.daily-close.cron=0 30 1 * * *").run { context ->
            assertThat(cronExpressions(context.getBean(ScheduledAnnotationBeanPostProcessor::class.java))).containsExactly("0 30 1 * * *")
        }
    }

    @Test
    fun UTC_컨테이너에서_떠도_한국_자정에_마감하고_그때_전날은_한국_날짜다() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        ServiceTimeZone.apply()
        val koreaEvening = LocalDateTime.of(2026, 12, 6, 23, 59, 30).atZone(KST).toInstant()

        contextRunner.run { context ->
            val trigger = context.getBean(ScheduledAnnotationBeanPostProcessor::class.java)
                .scheduledTasks.map { it.task }.filterIsInstance<CronTask>().single().trigger
            val next = trigger.nextExecution(SimpleTriggerContext(Clock.fixed(koreaEvening, ThreadPoolTaskScheduler().clock.zone)))!!

            assertThat(next).isEqualTo(LocalDateTime.of(2026, 12, 7, 0, 0).atZone(KST).toInstant())
            assertThat(LocalDate.now(Clock.fixed(next, ZoneId.systemDefault())).minusDays(1)).isEqualTo(LocalDate.of(2026, 12, 6))
        }
    }

    private fun cronExpressions(processor: ScheduledAnnotationBeanPostProcessor): List<String> =
        processor.scheduledTasks.map { it.task }.filterIsInstance<CronTask>().map { it.expression }

    companion object {
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
