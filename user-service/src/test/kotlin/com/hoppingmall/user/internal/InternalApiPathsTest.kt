package com.hoppingmall.user.internal

import com.hoppingmall.common.config.GatewayHeaderAuthenticationFilter
import com.hoppingmall.common.config.InternalTokenFilter
import com.hoppingmall.user.config.SecurityConfig
import com.hoppingmall.user.domain.Membership
import com.hoppingmall.user.domain.Seller
import com.hoppingmall.user.domain.enums.MembershipGrade
import com.hoppingmall.user.domain.repository.MembershipRepository
import com.hoppingmall.user.domain.repository.SellerRepository
import com.hoppingmall.user.support.fixture.fixture
import com.hoppingmall.user.support.withId
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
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

    @MockitoBean
    private lateinit var sellerRepository: SellerRepository

    @MockitoBean
    private lateinit var membershipRepository: MembershipRepository

    @Test
    fun 내부_토큰이_있고_판매자가_있어도_사용자_id로_판매자를_묻는_주소는_404다() {
        whenever(sellerRepository.findNullableByUserId(7L)).thenReturn(Seller.fixture(userId = 7L).withId(5L))

        mockMvc.get("/internal/api/v1/sellers/by-user/7") {
            header("X-Internal-Token", internalToken)
        }.andExpect { status { isNotFound() } }
    }

    @Test
    fun 회원_등급을_묻는_내부_API는_내부_토큰으로_그대로_응답한다() {
        whenever(membershipRepository.findByUserId(7L)).thenReturn(Membership(userId = 7L, grade = MembershipGrade.GOLD))

        mockMvc.get("/internal/api/v1/memberships/by-user/7") {
            header("X-Internal-Token", internalToken)
        }.andExpect {
            status { isOk() }
            jsonPath("$.grade") { value("GOLD") }
        }
    }
}
