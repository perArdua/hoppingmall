package com.hoppingmall.user.internal

import com.hoppingmall.common.config.GatewayHeaderAuthenticationFilter
import com.hoppingmall.common.config.InternalTokenFilter
import com.hoppingmall.user.config.SecurityConfig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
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
@Import(SecurityConfig::class, GatewayHeaderAuthenticationFilter::class, InternalTokenFilter::class)
class InternalApiPathsTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    @ParameterizedTest
    @ValueSource(strings = ["/internal/api/v1/sellers/by-user/7", "/internal/api/v1/memberships/by-user/7"])
    fun 내부_토큰이_있어도_없앤_주소는_404다(path: String) {
        mockMvc.get(path) {
            header("X-Internal-Token", internalToken)
        }.andExpect { status { isNotFound() } }
    }
}
