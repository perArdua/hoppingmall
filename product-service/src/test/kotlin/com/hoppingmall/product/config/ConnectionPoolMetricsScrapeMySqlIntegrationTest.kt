package com.hoppingmall.product.config

import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.zaxxer.hikari.HikariDataSource
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import java.sql.Connection
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@AutoConfigureObservability
@DisplayName("DB 연결 풀 지표 스크레이프")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ConnectionPoolMetricsScrapeMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var prometheusRegistry: PrometheusMeterRegistry

    @Test
    fun 풀이_바닥나면_사용_중과_기다리는_수와_최대가_스크레이프에_보인다() {
        val poolSize = dataSource.unwrap(HikariDataSource::class.java).maximumPoolSize
        val held = mutableListOf<Connection>()
        var waiting: Future<*>? = null
        try {
            repeat(poolSize) { held += dataSource.connection }
            waiting = executor.submit { dataSource.connection.use { } }
            awaitPending("보이지 않는다") { it >= 1.0 }

            assertThat(sample("hikaricp_connections_active")).isEqualTo(poolSize.toDouble())
            assertThat(sample("hikaricp_connections_max")).isEqualTo(poolSize.toDouble())
        } finally {
            held.forEach { it.close() }
        }
        waiting!!.get(10, TimeUnit.SECONDS)

        awaitPending("사라지지 않는다") { it == 0.0 }
        assertThat(sample("hikaricp_connections_acquire_seconds_count")).isGreaterThanOrEqualTo(poolSize + 1.0)
        assertThat(sample("hikaricp_connections_acquire_seconds_sum")).isPositive()
    }

    private fun awaitPending(failure: String, matches: (Double) -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            val pending = sample("hikaricp_connections_pending")
            if (matches(pending)) return
            check(System.nanoTime() < deadline) { "연결을 기다리는 스레드가 스크레이프에서 $failure: $pending" }
            Thread.sleep(50)
        }
    }

    private fun sample(name: String): Double =
        prometheusRegistry.scrape().lineSequence()
            .firstOrNull { it.startsWith("$name{") || it.startsWith("$name ") }
            ?.substringAfterLast(' ')
            ?.toDouble()
            ?: throw AssertionError("스크레이프에 ${name}가 없다")
}
