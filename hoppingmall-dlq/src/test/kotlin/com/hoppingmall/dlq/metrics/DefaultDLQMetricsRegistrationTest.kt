package com.hoppingmall.dlq.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.UnsatisfiedDependencyException
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.FilterType

@DisplayName("DefaultDLQMetrics 빈 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class DefaultDLQMetricsRegistrationTest {

    private val contextRunner = ApplicationContextRunner()
        .withUserConfiguration(DLQMetricsPackageScanConfig::class.java)

    @Test
    fun MeterRegistry가_자동_구성에서만_나와도_DefaultDLQMetrics가_등록되고_그_레지스트리에_기록한다() {
        contextRunner
            .withConfiguration(AutoConfigurations.of(MeterRegistryAutoConfiguration::class.java))
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBeansOfType(DLQMetrics::class.java))
                    .hasSize(1)
                    .hasEntrySatisfying("defaultDLQMetrics") { assertThat(it).isInstanceOf(DefaultDLQMetrics::class.java) }

                context.getBean(DLQMetrics::class.java).recordDlqRetrySuccess()

                val counters = context.getBean(MeterRegistry::class.java).meters.filterIsInstance<Counter>()
                assertThat(counters.sumOf { it.count() }).isEqualTo(1.0)
            }
    }

    @Test
    fun MeterRegistry가_없으면_지표_없이_뜨지_않고_기동이_실패한다() {
        contextRunner.run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure)
                .isInstanceOf(UnsatisfiedDependencyException::class.java)
                .hasMessageContaining("defaultDLQMetrics")
                .rootCause()
                .isInstanceOfSatisfying(NoSuchBeanDefinitionException::class.java) {
                    assertThat(it.beanType).isEqualTo(MeterRegistry::class.java)
                }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(
        basePackageClasses = [DLQMetrics::class],
        excludeFilters = [ComponentScan.Filter(type = FilterType.REGEX, pattern = [".*Test.*"])]
    )
    class DLQMetricsPackageScanConfig

    @AutoConfiguration
    class MeterRegistryAutoConfiguration {

        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
    }
}
