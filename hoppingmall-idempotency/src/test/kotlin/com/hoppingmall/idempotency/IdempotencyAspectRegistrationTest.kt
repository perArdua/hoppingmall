package com.hoppingmall.idempotency

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.redisson.api.RedissonClient
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.UnsatisfiedDependencyException
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType

@DisplayName("IdempotencyAspect 빈 등록")
@DisplayNameGeneration(ReplaceUnderscores::class)
class IdempotencyAspectRegistrationTest {

    private val contextRunner = ApplicationContextRunner()
        .withUserConfiguration(ScannedAspect::class.java)

    @Test
    fun RedissonClient가_자동_구성에서만_나와도_애스펙트가_등록된다() {
        contextRunner
            .withConfiguration(AutoConfigurations.of(RedissonClientAutoConfiguration::class.java))
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBeanNamesForType(IdempotencyAspect::class.java)).containsExactly("idempotencyAspect")
            }
    }

    @Test
    fun RedissonClient가_없으면_애스펙트_없이_뜨지_않고_기동이_실패한다() {
        contextRunner.run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure)
                .isInstanceOf(UnsatisfiedDependencyException::class.java)
                .hasMessageContaining("idempotencyAspect")
                .rootCause()
                .isInstanceOfSatisfying(NoSuchBeanDefinitionException::class.java) {
                    assertThat(it.beanType).isEqualTo(RedissonClient::class.java)
                }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(
        basePackageClasses = [IdempotencyAspect::class],
        useDefaultFilters = false,
        includeFilters = [ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = [IdempotencyAspect::class])]
    )
    class ScannedAspect {

        @Bean
        fun idempotencyService(): IdempotencyService = mock()

        @Bean
        fun objectMapper(): ObjectMapper = ObjectMapper()
    }

    @AutoConfiguration
    class RedissonClientAutoConfiguration {

        @Bean
        fun redisson(): RedissonClient = mock()
    }
}
