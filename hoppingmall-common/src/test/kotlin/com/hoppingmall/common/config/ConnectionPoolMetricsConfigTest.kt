package com.hoppingmall.common.config

import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy
import java.util.function.Supplier
import javax.sql.DataSource

@DisplayName("DB 연결 풀 지표 연결")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ConnectionPoolMetricsConfigTest {

    private val runner = ApplicationContextRunner().withUserConfiguration(ConnectionPoolMetricsConfig::class.java)

    @Test
    fun 연결_풀을_지표_저장소에_잇는다() {
        val pool = HikariDataSource()
        runner.withRegistry().withDataSource(pool).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(pool.metricsTrackerFactory).isInstanceOf(MicrometerMetricsTrackerFactory::class.java)
        }
    }

    @Test
    fun 감싼_DataSource_안의_연결_풀도_잇는다() {
        val pool = HikariDataSource()
        runner.withRegistry().withDataSource(LazyConnectionDataSourceProxy(pool)).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(pool.metricsTrackerFactory).isInstanceOf(MicrometerMetricsTrackerFactory::class.java)
        }
    }

    @Test
    fun 이미_이어진_연결_풀은_건드리지_않는다() {
        val alreadyBound = mock<MetricsTrackerFactory>()
        val pool = HikariDataSource().apply { metricsTrackerFactory = alreadyBound }
        runner.withRegistry().withDataSource(pool).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(pool.metricsTrackerFactory).isSameAs(alreadyBound)
        }
    }

    @Test
    fun 연결_풀이_여럿이면_모두_잇는다() {
        val pools = listOf(HikariDataSource(), HikariDataSource())
        runner.withRegistry()
            .withBean("firstDataSource", DataSource::class.java, Supplier { pools[0] })
            .withBean("secondDataSource", DataSource::class.java, Supplier { pools[1] })
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(pools).allSatisfy { pool ->
                    assertThat(pool.metricsTrackerFactory).isInstanceOf(MicrometerMetricsTrackerFactory::class.java)
                }
            }
    }

    @Test
    fun 지표_저장소를_이미_가진_연결_풀은_건드리지_않고_뜬다() {
        val pool = HikariDataSource().apply { metricRegistry = SimpleMeterRegistry() }
        runner.withRegistry().withDataSource(pool).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(pool.metricsTrackerFactory).isNull()
        }
    }

    @Test
    fun 지표_저장소가_없으면_아무것도_하지_않고_뜬다() {
        val pool = HikariDataSource()
        runner.withDataSource(pool).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(pool.metricsTrackerFactory).isNull()
        }
    }

    @Test
    fun DataSource가_없어도_뜬다() {
        runner.withRegistry().run { context -> assertThat(context).hasNotFailed() }
    }

    private fun ApplicationContextRunner.withRegistry() =
        withBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })

    private fun ApplicationContextRunner.withDataSource(dataSource: DataSource) =
        withBean(DataSource::class.java, Supplier { dataSource })
}
