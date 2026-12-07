package com.hoppingmall.common.time

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

@DisplayName("서비스 JVM 기본 시간대")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ServiceTimeZoneTest {

    private val originalTimeZone: TimeZone = TimeZone.getDefault()

    @AfterEach
    fun restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone)
    }

    @Test
    fun UTC로_뜬_JVM도_한국_시각으로_맞춘다() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

        ServiceTimeZone.apply()

        assertThat(ZoneId.systemDefault()).isEqualTo(ZoneId.of("Asia/Seoul"))
        assertThat(Duration.between(LocalDateTime.now(), LocalDateTime.now(ZoneId.of("Asia/Seoul"))).abs())
            .isLessThan(Duration.ofMinutes(1))
    }
}
