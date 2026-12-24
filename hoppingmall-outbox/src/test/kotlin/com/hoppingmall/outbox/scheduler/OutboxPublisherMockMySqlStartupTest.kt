package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.time.LocalDateTime
import javax.sql.DataSource

@DisplayName("제품 이름만 MySQL로 답하는 목 DataSource로 띄운 outbox 발행기와 깨우기의 기본 기동")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OutboxPublisherMockMySqlStartupTest {

    private val contextRunner = ApplicationContextRunner()
        .withBean(OutboxEventRepository::class.java, { mock<OutboxEventRepository>() })
        .withBean(KafkaTemplate::class.java, { mock<KafkaTemplate<String, Any>>() })
        .withBean(OutboxMetrics::class.java, { mock<OutboxMetrics>() })
        .withBean(AvroEventConverter::class.java, { mock<AvroEventConverter>() })
        .withBean(PlatformTransactionManager::class.java, { mock<PlatformTransactionManager>() })
        .withBean(OutboxBrokerBackoff::class.java)
        .withBean(OutboxPublisherStartupCheck::class.java)
        .withBean(OutboxPublishResultRecorder::class.java)
        .withBean(OutboxEventClaimer::class.java)
        .withBean(OutboxKafkaSender::class.java)
        .withBean(OutboxClaimedEventDeliverer::class.java)
        .withBean(OutboxEventPublisher::class.java)
        .withBean(DataSource::class.java, { dataSourceReportingMySql() })

    @Test
    fun 기본_설정이면_컨텍스트가_경고_없이_뜨고_발행기는_잠금_조회로_일괄_선점한다() {
        val problems = captureProblems {
            contextRunner.run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(OutboxEventPublisher::class.java)

                context.getBean(OutboxEventPublisher::class.java).publishPendingEvents()

                verify(context.getBean(OutboxEventRepository::class.java))
                    .lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())
            }
        }

        assertThat(problems).isEmpty()
    }

    @Test
    fun 기본_설정이면_커밋_뒤_깨우기_요청이_발행기를_깨워_잠금_조회로_일괄_선점한다() {
        contextRunner.withBean(OutboxPublishWaker::class.java).run { context ->
            assertThat(context).hasNotFailed()

            context.getBean(OutboxPublishWaker::class.java).requestAfterCommit()

            verify(context.getBean(OutboxEventRepository::class.java), timeout(5_000))
                .lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())
        }
    }

    @Test
    fun 빈이_만들어질_때_선점_한도_부등식을_검사해_서지_않으면_경고를_남기고_컨텍스트는_뜬다() {
        val problems = captureProblems {
            contextRunner
                .withPropertyValues("outbox.maintenance.stale-threshold-ms=60000")
                .run { context -> assertThat(context).hasNotFailed() }
        }

        assertThat(problems).hasSize(1)
        assertThat(problems[0]).contains(
            "max-claim-age-ms(300000)",
            "transaction.timeout.ms(60000)",
            "broker-tx-cleanup-ms(10000)",
            "stale-threshold-ms(60000)"
        )
    }

    @Test
    fun 변환_실패_뒤_기다리는_시간과_미룰_수_있는_횟수를_설정하면_결과_기록_부품이_그_값을_쓴다() {
        contextRunner
            .withPropertyValues(
                "outbox.publish.conversion-retry-wait-ms=1500",
                "outbox.publish.unknown-type-max-deferrals=2"
            )
            .run { context ->
                assertThat(context).hasNotFailed()
                val claimedAt = LocalDateTime.of(2026, 12, 25, 3, 0)

                context.getBean(OutboxPublishResultRecorder::class.java)
                    .deferOrParkUnknownTypes(listOf(unknownTypeEvent(1L, deferralCount = 1), unknownTypeEvent(2L, deferralCount = 2)), claimedAt)

                val repository = context.getBean(OutboxEventRepository::class.java)
                verify(repository)
                    .deferClaimedEvents(eq(listOf(1L)), any(), eq(claimedAt.plusNanos(1_500_000_000)), any(), any(), any())
                verify(repository).parkClaimedEvents(eq(listOf(2L)), any(), any(), any(), any(), any())
            }
    }

    @Test
    fun 변환_실패_뒤_기다리는_시간을_0으로_설정하면_설정_키를_알려_주며_컨텍스트가_뜨지_않는다() {
        contextRunner
            .withPropertyValues("outbox.publish.conversion-retry-wait-ms=0")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure)
                    .hasRootCauseInstanceOf(IllegalStateException::class.java)
                    .hasStackTraceContaining("outbox.publish.conversion-retry-wait-ms must be positive but was 0")
            }
    }

    @Test
    fun 모르는_타입을_미룰_수_있는_횟수를_0으로_설정하면_설정_키를_알려_주며_컨텍스트가_뜨지_않는다() {
        contextRunner
            .withPropertyValues("outbox.publish.unknown-type-max-deferrals=0")
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure)
                    .hasRootCauseInstanceOf(IllegalStateException::class.java)
                    .hasStackTraceContaining("outbox.publish.unknown-type-max-deferrals must be at least 1 but was 0")
            }
    }

    private fun unknownTypeEvent(id: Long, deferralCount: Int): OutboxEvent =
        OutboxEvent(
            aggregateType = "Shipment",
            aggregateId = id.toString(),
            eventType = "ShipmentDelayed",
            eventData = "{}",
            topic = "shipment",
            status = OutboxStatus.RETRYING
        ).also {
            ReflectionTestUtils.setField(it, "id", id)
            it.deferralCount = deferralCount
        }

    private fun dataSourceReportingMySql(): DataSource {
        val metaData = mock<DatabaseMetaData>()
        whenever(metaData.databaseProductName).thenReturn("MySQL")
        val connection = mock<Connection>()
        whenever(connection.metaData).thenReturn(metaData)
        val dataSource = mock<DataSource>()
        whenever(dataSource.connection).thenReturn(connection)
        return dataSource
    }

    private fun captureProblems(action: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }
    }
}
