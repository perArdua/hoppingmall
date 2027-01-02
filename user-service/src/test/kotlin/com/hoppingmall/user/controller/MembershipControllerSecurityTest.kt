package com.hoppingmall.user.controller

import com.hoppingmall.user.auth.cookie.RefreshTokenCookies
import com.hoppingmall.user.config.SecurityConfig
import com.hoppingmall.user.domain.enums.MembershipGrade
import com.hoppingmall.user.dto.response.MembershipResponse
import com.hoppingmall.user.service.MembershipCommandService
import com.hoppingmall.user.service.MembershipQueryService
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("회원 id로 멤버십 조회 권한")
@DisplayNameGeneration(ReplaceUnderscores::class)
@WebMvcTest(controllers = [MembershipController::class])
@ActiveProfiles("test")
@Import(SecurityConfig::class)
class MembershipControllerSecurityTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var membershipCommandService: MembershipCommandService

    @MockitoBean
    private lateinit var membershipQueryService: MembershipQueryService

    @MockitoBean
    private lateinit var refreshTokenCookies: RefreshTokenCookies

    @MockitoBean
    private lateinit var tracer: Tracer

    @Test
    fun 구매자가_다른_회원의_멤버십을_조회하면_403_MBR003이고_조회하지_않는다() {
        mockMvc.get("/api/v1/memberships/users/4") {
            header("X-User-Id", "3")
            header("x-user-role", "BUYER")
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MBR003") }
            jsonPath("$.data") { doesNotExist() }
        }
        verify(membershipQueryService, never()).getMembershipByUserId(any())
    }

    @Test
    fun 판매자가_다른_회원의_멤버십을_조회하면_403이다() {
        mockMvc.get("/api/v1/memberships/users/3") {
            header("X-User-Id", "2")
            header("x-user-role", "SELLER")
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MBR003") }
        }
    }

    @Test
    fun 없는_회원_id여도_남이면_404가_아니라_403이다() {
        mockMvc.get("/api/v1/memberships/users/999999") {
            header("X-User-Id", "3")
            header("x-user-role", "BUYER")
        }.andExpect {
            status { isForbidden() }
        }
        verify(membershipQueryService, never()).getMembershipByUserId(any())
    }

    @Test
    fun 본인_id로_조회하면_200이다() {
        whenever(membershipQueryService.getMembershipByUserId(3L)).thenReturn(membershipResponse(3L))

        mockMvc.get("/api/v1/memberships/users/3") {
            header("X-User-Id", "3")
            header("x-user-role", "BUYER")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.user_id") { value(3) }
            jsonPath("$.data.grade") { value("BRONZE") }
        }
    }

    @Test
    fun 관리자는_다른_회원의_멤버십을_조회할_수_있다() {
        whenever(membershipQueryService.getMembershipByUserId(4L)).thenReturn(membershipResponse(4L))

        mockMvc.get("/api/v1/memberships/users/4") {
            header("X-User-Id", "1")
            header("x-user-role", "ADMIN")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.user_id") { value(4) }
        }
    }

    @Test
    fun 로그인하지_않으면_조회하지_않는다() {
        mockMvc.get("/api/v1/memberships/users/4").andExpect {
            status { isForbidden() }
        }
        verify(membershipQueryService, never()).getMembershipByUserId(any())
    }

    private fun membershipResponse(userId: Long) = MembershipResponse(
        id = userId,
        userId = userId,
        grade = MembershipGrade.BRONZE,
        gradeName = MembershipGrade.BRONZE.gradeName,
        totalSpent = BigDecimal.ZERO,
        pointEarningRate = MembershipGrade.BRONZE.pointEarningRate,
        discountRate = MembershipGrade.BRONZE.discountRate,
        nextGrade = MembershipGrade.SILVER,
        amountToNextGrade = MembershipGrade.SILVER.requiredAmount,
        createdAt = LocalDateTime.of(2026, 1, 1, 0, 0),
        updatedAt = null
    )

    @Test
    fun 내부_경로는_인증이_없으면_옛_내부_토큰을_보내도_403이고_로그인했으면_404다() {
        mockMvc.get("/internal/api/v1/memberships/by-user/7")
            .andExpect { status { isForbidden() } }
        mockMvc.get("/internal/api/v1/memberships/by-user/7") {
            header("X-Internal-Token", "test-internal-token")
        }.andExpect { status { isForbidden() } }
        mockMvc.get("/internal/api/v1/memberships/by-user/7") {
            header("X-User-Id", "1")
            header("x-user-role", "BUYER")
        }.andExpect { status { isNotFound() } }
    }
}
