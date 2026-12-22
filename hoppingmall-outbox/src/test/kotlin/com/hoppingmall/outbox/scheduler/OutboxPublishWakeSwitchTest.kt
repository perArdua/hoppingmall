package com.hoppingmall.outbox.scheduler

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
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Connection
import java.sql.DatabaseMetaData
import javax.sql.DataSource

@DisplayName("outbox.publish.wake-on-commit 스위치")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OutboxPublishWakeSwitchTest {

    private val contextRunner = ApplicationContextRunner()
        .withBean(OutboxEventRepository::class.java, { mock<OutboxEventRepository>() })
        .withBean(KafkaTemplate::class.java, { mock<KafkaTemplate<String, Any>>() })
        .withBean(OutboxMetrics::class.java, { mock<OutboxMetrics>() })
        .withBean(AvroEventConverter::class.java, { mock<AvroEventConverter>() })
        .withBean(PlatformTransactionManager::class.java, { mock<PlatformTransactionManager>() })
        .withBean(OutboxBrokerBackoff::class.java)
        .withBean(OutboxEventPublisher::class.java)
        .withBean(OutboxPublishWaker::class.java)
        .withBean(DataSource::class.java, { dataSourceReportingMySql() })

    @Test
    fun 설정으로_커밋_뒤_깨우기를_끌_수_있다() {
        contextRunner
            .withPropertyValues("outbox.publish.wake-on-commit=false")
            .run { context ->
                assertThat(ReflectionTestUtils.getField(context.getBean(OutboxPublishWaker::class.java), "enabled"))
                    .isEqualTo(false)
            }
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
}
