package com.hoppingmall.common.startup

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("운영 프로필 없이 뜨는 것을 막는 기동 검사")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(OutputCaptureExtension::class)
class RequiredProfileCheckTest {

    @BeforeEach
    fun setUp() {
        createdBeans.set(0)
    }

    @Test
    fun 프로필이_없으면_빈을_만들기_전에_멈추고_무엇을_설정할지_한_줄로_알린다(output: CapturedOutput) {
        val thrown = catchThrowable { run("") }

        assertThat(thrown)
            .isExactlyInstanceOf(RequiredProfileMissingException::class.java)
            .hasMessage(NO_PROFILE_MESSAGE)
            .hasNoCause()
        assertThat(createdBeans).hasValue(0)
        assertThat(output.out.lines().map { it.trim() }.filter { it.isNotEmpty() })
            .containsSubsequence("APPLICATION FAILED TO START", "Description:", NO_PROFILE_MESSAGE)
        assertThat(output.all).doesNotContain("Application run failed", "\tat ")
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = ["test|test", "grpc|grpc", "dokcer|dokcer", "local,grpc|local,grpc"])
    fun docker도_k8s도_아닌_프로필만_있으면_켜져_있는_프로필을_적어_멈춘다(profiles: String, reported: String) {
        val thrown = catchThrowable { run(profiles) }

        assertThat(thrown)
            .isExactlyInstanceOf(RequiredProfileMissingException::class.java)
            .hasMessage(
                "Spring profile is missing: neither docker nor k8s is active (active profiles: $reported). " +
                    "Set SPRING_PROFILES_ACTIVE=docker or SPRING_PROFILES_ACTIVE=k8s."
            )
        assertThat(createdBeans).hasValue(0)
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s", "docker,grpc", "k8s,grpc", "docker,chaos"])
    fun docker나_k8s가_켜져_있으면_그대로_뜬다(profiles: String) {
        run(profiles).use { context ->
            assertThat(context.isActive).isTrue()
            assertThat(createdBeans).hasValue(1)
        }
    }

    private fun run(profiles: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(ProbeConfig::class.java)
            .web(WebApplicationType.NONE)
            .initializers(RequiredProfileCheck())
            .run("--spring.profiles.active=$profiles")

    @Configuration(proxyBeanMethods = false)
    class ProbeConfig {

        @Bean
        fun probe(): String = "probe-${createdBeans.incrementAndGet()}"
    }

    companion object {
        private const val NO_PROFILE_MESSAGE =
            "Spring profile is missing: neither docker nor k8s is active (active profiles: none). " +
                "Set SPRING_PROFILES_ACTIVE=docker or SPRING_PROFILES_ACTIVE=k8s."
        private val createdBeans = AtomicInteger()
    }
}
