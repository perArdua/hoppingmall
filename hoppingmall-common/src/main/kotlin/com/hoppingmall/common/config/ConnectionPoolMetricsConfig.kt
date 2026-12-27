package com.hoppingmall.common.config

import com.zaxxer.hikari.HikariConfigMXBean
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.jdbc.DataSourceUnwrapper
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import javax.sql.DataSource

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["io.micrometer.core.instrument.MeterRegistry", "com.zaxxer.hikari.HikariDataSource"])
class ConnectionPoolMetricsConfig {

    @Bean
    fun connectionPoolMetricsInitializer(
        dataSources: ObjectProvider<DataSource>,
        meterRegistry: ObjectProvider<MeterRegistry>
    ): SmartInitializingSingleton = SmartInitializingSingleton {
        meterRegistry.ifAvailable { registry ->
            dataSources.stream()
                .toList()
                .mapNotNull { DataSourceUnwrapper.unwrap(it, HikariConfigMXBean::class.java, HikariDataSource::class.java) }
                .filter { it.metricsTrackerFactory == null && it.metricRegistry == null }
                .forEach { it.metricsTrackerFactory = MicrometerMetricsTrackerFactory(registry) }
        }
    }
}
