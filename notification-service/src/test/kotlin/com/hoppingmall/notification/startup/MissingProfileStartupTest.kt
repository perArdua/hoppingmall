package com.hoppingmall.notification.startup

import com.hoppingmall.common.startup.RequiredProfileMissingException
import com.hoppingmall.notification.main
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import java.util.TimeZone

@DisplayName("프로필 없이 main으로 띄울 때의 기동 중단")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class MissingProfileStartupTest {

    private val originalTimeZone: TimeZone = TimeZone.getDefault()

    @AfterEach
    fun restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone)
    }

    @Test
    fun 프로필_없이_띄우면_DB에_붙기_전에_프로필이_없다는_말로_멈춘다() {
        val thrown = catchThrowable { main(arrayOf("--spring.profiles.active=")) }

        assertThat(thrown)
            .isExactlyInstanceOf(RequiredProfileMissingException::class.java)
            .hasMessage(
                "Spring profile is missing: neither docker nor k8s is active (active profiles: none). " +
                    "Set SPRING_PROFILES_ACTIVE=docker or SPRING_PROFILES_ACTIVE=k8s."
            )
            .hasNoCause()
    }
}
