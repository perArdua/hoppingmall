package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager

@DisplayName("OutboxPublisherStartupCheck")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxPublisherStartupCheckTest {

    @Mock
    private lateinit var kafkaTemplate: KafkaTemplate<String, Any>

    @Test
    fun 기본_설정이면_프로듀서_설정을_읽어_경고_없이_통과한다() {
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer())

        val logs = captureLogs { check.warnIfClaimAgeExceedsStaleWindow() }

        assertThat(logs).isEmpty()
        verify(kafkaTemplate).producerFactory
    }

    @Test
    fun 선점_한도_부등식이_서지_않으면_발행기의_로거_이름으로_경고_한_줄을_남기고_통과한다() {
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer())
        ReflectionTestUtils.setField(check, "staleThresholdMs", 60_000L)

        val logs = captureLogs { check.warnIfClaimAgeExceedsStaleWindow() }

        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.WARN)
        assertThat(logs[0].loggerName).isEqualTo(PUBLISHER_LOGGER_NAME)
        assertThat(logs[0].formattedMessage).isEqualTo(
            "Outbox claim age guard cannot rule out duplicate publish: " +
                "outbox.publish.max-claim-age-ms(300000) + transaction.timeout.ms(60000) " +
                "+ outbox.publish.broker-tx-cleanup-ms(10000) " +
                "is not less than outbox.maintenance.stale-threshold-ms(60000)"
        )
    }

    @Test
    fun 부등식_경고는_선점_부품이_가진_한도를_읽어_남긴다() {
        val claimer = claimer().also { ReflectionTestUtils.setField(it, "maxClaimAgeMs", 1_234L) }
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer)
        ReflectionTestUtils.setField(check, "staleThresholdMs", 60_000L)

        val logs = captureLogs { check.warnIfClaimAgeExceedsStaleWindow() }

        assertThat(logs).hasSize(1)
        assertThat(logs[0].formattedMessage).contains("outbox.publish.max-claim-age-ms(1234)")
    }

    private fun claimer(): OutboxEventClaimer =
        OutboxEventClaimer(mock<OutboxEventRepository>(), mock<PlatformTransactionManager>())

    private fun captureLogs(action: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PUBLISHER_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.toList()
    }

    companion object {
        private const val PUBLISHER_LOGGER_NAME = "com.hoppingmall.outbox.scheduler.OutboxEventPublisher"
    }
}
