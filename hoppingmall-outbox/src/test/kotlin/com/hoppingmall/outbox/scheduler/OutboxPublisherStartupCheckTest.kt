package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.SQLException
import javax.sql.DataSource

@DisplayName("OutboxPublisherStartupCheck")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxPublisherStartupCheckTest {

    @Mock
    private lateinit var kafkaTemplate: KafkaTemplate<String, Any>

    @Test
    fun 연결된_DB가_MySQL이면_연결을_돌려주고_프로듀서_설정을_읽어_경고_없이_통과한다() {
        val connection = connectionReporting("MySQL")
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer(), dataSourceOf(connection))

        val logs = captureLogs { check.verify() }

        assertThat(logs).isEmpty()
        verify(connection).close()
        verify(kafkaTemplate).producerFactory
    }

    @Test
    fun 연결된_DB가_MySQL이_아니면_무엇을_고칠지_알리는_예외로_멈추고_프로듀서_설정은_읽지_않는다() {
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer(), dataSourceOf(connectionReporting("H2")))

        assertThatThrownBy { check.verify() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage(
                "Outbox publisher cannot start: the connected database is H2, but its claim queries need MySQL; " +
                    "point spring.datasource.url at a MySQL database"
            )
        verify(kafkaTemplate, never()).producerFactory
    }

    @Test
    fun DB_제품_이름을_읽지_못하면_원인을_실은_예외로_멈춘다() {
        val failure = SQLException("connection refused")
        val dataSource = mock<DataSource>()
        whenever(dataSource.connection).thenThrow(failure)
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer(), dataSource)

        assertThatThrownBy { check.verify() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage(
                "Outbox publisher cannot start: could not confirm that the connected database is MySQL " +
                    "(connection refused); check the datasource connection and start again"
            )
            .hasCause(failure)
        verify(kafkaTemplate, never()).producerFactory
    }

    @Test
    fun DataSource가_없으면_예외로_멈춘다() {
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer())

        assertThatThrownBy { check.verify() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage(
                "Outbox publisher cannot start: no DataSource was injected, so it cannot confirm that the database is MySQL; " +
                    "register a MySQL DataSource bean"
            )
        verify(kafkaTemplate, never()).producerFactory
    }

    @Test
    fun 선점_한도_부등식이_서지_않으면_발행기의_로거_이름으로_경고_한_줄을_남기고_통과한다() {
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer(), dataSourceOf(connectionReporting("MySQL")))
        ReflectionTestUtils.setField(check, "staleThresholdMs", 60_000L)

        val logs = captureLogs { check.verify() }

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
        val check = OutboxPublisherStartupCheck(kafkaTemplate, claimer, dataSourceOf(connectionReporting("MySQL")))
        ReflectionTestUtils.setField(check, "staleThresholdMs", 60_000L)

        val logs = captureLogs { check.verify() }

        assertThat(logs).hasSize(1)
        assertThat(logs[0].formattedMessage).contains("outbox.publish.max-claim-age-ms(1234)")
    }

    private fun claimer(): OutboxEventClaimer =
        OutboxEventClaimer(mock<OutboxEventRepository>(), mock<PlatformTransactionManager>())

    private fun connectionReporting(productName: String): Connection {
        val metaData = mock<DatabaseMetaData>()
        whenever(metaData.databaseProductName).thenReturn(productName)
        val connection = mock<Connection>()
        whenever(connection.metaData).thenReturn(metaData)
        return connection
    }

    private fun dataSourceOf(connection: Connection): DataSource {
        val dataSource = mock<DataSource>()
        whenever(dataSource.connection).thenReturn(connection)
        return dataSource
    }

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
