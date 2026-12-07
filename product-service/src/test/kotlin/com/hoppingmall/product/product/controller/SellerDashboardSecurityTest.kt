package com.hoppingmall.product.product.controller

import com.hoppingmall.product.support.TestCacheConfig
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

@DisplayName("판매자 대시보드 역할 검사")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(properties = ["spring.main.allow-bean-definition-overriding=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestCacheConfig::class)
class SellerDashboardSecurityTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @ParameterizedTest
    @CsvSource(
        "BUYER,/api/v1/seller/dashboard/overview",
        "BUYER,/api/v1/seller/dashboard/today",
        "BUYER,/api/v1/seller/dashboard/products/1",
        "BUYER,/api/v1/seller/dashboard/daily?productId=1&startDate=2026-12-01&endDate=2026-12-07",
        "BUYER,/api/v1/seller/dashboard/hourly?productId=1&date=2026-12-07",
        "ADMIN,/api/v1/seller/dashboard/overview",
        "ADMIN,/api/v1/seller/dashboard/today"
    )
    fun 판매자가_아니면_대시보드는_403과_권한_없음_코드다(role: String, path: String) {
        mockMvc.get(path) {
            header("X-User-Id", NON_SELLER_ID.toString())
            header("x-user-role", role)
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("A002") }
            jsonPath("$.data") { doesNotExist() }
        }
    }

    @Test
    fun 판매자는_자기_대시보드를_조회한다() {
        mockMvc.get("/api/v1/seller/dashboard/today") {
            header("X-User-Id", SELLER_ID.toString())
            header("x-user-role", "SELLER")
        }.andExpect {
            status { isOk() }
            jsonPath("$.code") { value("SUCCESS") }
            jsonPath("$.data.total_products") { value(0) }
        }

        mockMvc.get("/api/v1/seller/dashboard/overview") {
            header("X-User-Id", SELLER_ID.toString())
            header("x-user-role", "SELLER")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.content") { isArray() }
        }
    }

    companion object {
        private const val SELLER_ID = 8_601L
        private const val NON_SELLER_ID = 8_602L
    }
}
