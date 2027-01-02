package com.hoppingmall.user.internal

import com.hoppingmall.common.config.GatewayHeaderAuthenticationFilter
import com.hoppingmall.user.config.SecurityConfig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

@DisplayName("user-service의 내부 HTTP API")
@DisplayNameGeneration(ReplaceUnderscores::class)
@WebMvcTest(
    useDefaultFilters = false,
    includeFilters = [
        ComponentScan.Filter(
            type = FilterType.REGEX,
            pattern = ["com\\.hoppingmall\\.user\\.internal\\..*Controller"]
        )
    ]
)
@ActiveProfiles("test")
@Import(SecurityConfig::class, GatewayHeaderAuthenticationFilter::class)
class InternalApiPathsTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @ParameterizedTest
    @ValueSource(strings = ["/internal/api/v1/sellers/by-user/7", "/internal/api/v1/memberships/by-user/7"])
    fun 없앤_주소는_인증이_없으면_옛_내부_토큰을_보내도_403이고_로그인했으면_404다(path: String) {
        mockMvc.get(path)
            .andExpect { status { isForbidden() } }
        mockMvc.get(path) {
            header("X-Internal-Token", "test-internal-token")
        }.andExpect { status { isForbidden() } }
        mockMvc.get(path) {
            header("X-User-Id", "1")
            header("x-user-role", "BUYER")
        }.andExpect { status { isNotFound() } }
    }
}
