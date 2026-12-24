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
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.transaction.PlatformTransactionManager
import javax.sql.DataSource

@DisplayName("MySQL이 아닌 DB에 연결된 outbox 발행기의 기동")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OutboxPublisherNonMySqlStartupTest {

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

    @Test
    fun MySQL_호환_모드의_H2에_연결되어_있으면_컨텍스트가_뜨지_못하고_무엇을_고칠지_알린다() {
        contextRunner
            .withBean(DataSource::class.java, { DriverManagerDataSource("jdbc:h2:mem:outbox-startup;MODE=MYSQL") })
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure)
                    .hasRootCauseInstanceOf(IllegalStateException::class.java)
                    .hasRootCauseMessage(
                        "Outbox publisher cannot start: the connected database is H2, but its claim queries need MySQL; " +
                            "point spring.datasource.url at a MySQL database"
                    )
            }
    }

    @Test
    fun DataSource_빈이_없으면_컨텍스트가_뜨지_못한다() {
        contextRunner.run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure)
                .hasRootCauseInstanceOf(IllegalStateException::class.java)
                .hasRootCauseMessage(
                    "Outbox publisher cannot start: no DataSource was injected, so it cannot confirm that the database is MySQL; " +
                        "register a MySQL DataSource bean"
                )
        }
    }
}
