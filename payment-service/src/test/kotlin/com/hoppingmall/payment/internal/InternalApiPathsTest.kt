package com.hoppingmall.payment.internal

import com.hoppingmall.common.config.GatewayHeaderAuthenticationFilter
import com.hoppingmall.common.config.InternalTokenFilter
import com.hoppingmall.payment.config.SecurityConfig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request

@DisplayName("payment-service의 내부 HTTP API")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@WebMvcTest(
    useDefaultFilters = false,
    includeFilters = [
        ComponentScan.Filter(
            type = FilterType.REGEX,
            pattern = ["com\\.hoppingmall\\.payment\\.internal\\..*Controller"]
        )
    ]
)
@Import(SecurityConfig::class, GatewayHeaderAuthenticationFilter::class, InternalTokenFilter::class)
class InternalApiPathsTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    @ParameterizedTest
    @CsvSource(
        "POST, /internal/api/v1/payments/by-order/42/cancel",
        "GET, /internal/api/v1/points/by-user/10/balance",
        "POST, /internal/api/v1/coupons/1/restore?userId=10"
    )
    fun 내부_토큰이_있어도_없앤_주소는_404다(method: String, path: String) {
        mockMvc.request(HttpMethod.valueOf(method), path) {
            header("X-Internal-Token", internalToken)
        }.andExpect { status { isNotFound() } }
    }
}
