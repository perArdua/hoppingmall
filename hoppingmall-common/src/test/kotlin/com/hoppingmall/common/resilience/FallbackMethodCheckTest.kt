package com.hoppingmall.common.resilience

import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test

@DisplayName("대체 메서드 검사")
@DisplayNameGeneration(ReplaceUnderscores::class)
class FallbackMethodCheckTest {

    @Test
    fun 대체_메서드를_하나도_찾지_못하면_통과하지_않고_실패한다() {
        assertThatThrownBy { FallbackMethodCheck.assertFallbacksOfMainClasses(FallbackMethodCheckTest::class.java) }
            .isInstanceOf(AssertionError::class.java)
            .hasMessageContaining("com.hoppingmall.common.resilience 아래에서 fallbackMethod를 지정한 메서드")
    }
}
