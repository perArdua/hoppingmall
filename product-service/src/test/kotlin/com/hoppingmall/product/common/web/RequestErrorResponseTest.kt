package com.hoppingmall.product.common.web

import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request

@DisplayName("잘못된 요청의 오류 응답 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@AutoConfigureMockMvc
class RequestErrorResponseTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @ParameterizedTest
    @ValueSource(
        strings = [
            "POST inventory/1/decrease?quantity=1",
            "POST inventory/1/increase?quantity=1",
            "POST inventory/1/reserve?quantity=1",
            "POST inventory/batch-reserve",
            "POST inventory/reservations/batch-confirm",
            "POST inventory/reservations/rsv-1/cancel",
            "POST inventory/reservations/batch-cancel",
            "POST inventory/reservations/batch-cancel-confirmed",
            "POST inventory/buckets/backfill",
            "POST products/review-summary/backfill",
            "POST product-statistics/1/refund?quantity=1&amount=1000",
            "GET products/1/image-url"
        ]
    )
    fun 지운_내부_주소는_인증이_없으면_옛_내부_토큰을_보내도_401이고_로그인했으면_404를_응답한다(removed: String) {
        val (method, path) = removed.split(" ")

        mockMvc.request(HttpMethod.valueOf(method), "/internal/api/v1/$path") {
            header("X-Internal-Token", "test-internal-token")
        }.andExpect { status { isUnauthorized() } }
        mockMvc.request(HttpMethod.valueOf(method), "/internal/api/v1/$path") {
            header("X-User-Id", "1")
            header("x-user-role", "BUYER")
            contentType = MediaType.APPLICATION_JSON
            content = "[]"
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("REQ001") }
        }
    }

    @Test
    fun 로그인한_사용자가_없는_외부_경로를_GET하면_404를_응답한다() {
        mockMvc.get("/api/v1/no-such-path") {
            header("X-User-Id", "1")
            header("x-user-role", "BUYER")
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("REQ001") }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["{\"product_id\":", ""])
    fun 본문이_JSON으로_읽히지_않거나_없으면_400을_응답한다(body: String) {
        mockMvc.post("/api/v1/wishlists") {
            header("X-User-Id", "1")
            header("x-user-role", "BUYER")
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
        }
    }
}
