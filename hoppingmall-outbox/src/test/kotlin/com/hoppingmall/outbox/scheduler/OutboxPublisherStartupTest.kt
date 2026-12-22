package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Connection
import java.sql.DatabaseMetaData
import javax.sql.DataSource

@DisplayName("MySQL에 연결된 outbox 발행기의 기동")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OutboxPublisherStartupTest {

    private val contextRunner = ApplicationContextRunner()
        .withBean(OutboxEventRepository::class.java, { mock<OutboxEventRepository>() })
        .withBean(KafkaTemplate::class.java, { mock<KafkaTemplate<String, Any>>() })
        .withBean(OutboxMetrics::class.java, { mock<OutboxMetrics>() })
        .withBean(AvroEventConverter::class.java, { mock<AvroEventConverter>() })
        .withBean(PlatformTransactionManager::class.java, { mock<PlatformTransactionManager>() })
        .withBean(OutboxBrokerBackoff::class.java)
        .withBean(OutboxEventPublisher::class.java)
        .withBean(DataSource::class.java, { mySqlDataSource() })

    @Test
    fun 기본_설정이면_컨텍스트가_뜨고_경고를_남기지_않는다() {
        val problems = captureProblems {
            contextRunner.run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(OutboxEventPublisher::class.java)
            }
        }

        assertThat(problems).isEmpty()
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

    private fun mySqlDataSource(): DataSource {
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
