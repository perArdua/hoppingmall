package com.hoppingmall.consistency.api

import com.hoppingmall.consistency.auth.TestTokens
import com.hoppingmall.consistency.violation.Violation
import com.hoppingmall.consistency.violation.ViolationRepository
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.LocalDateTime

@WebMvcTest(ViolationController::class, properties = ["jwt.secret=${TestTokens.SECRET}"])
@DisplayName("위반 API 오류 봉투")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ViolationErrorEnvelopeTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var repository: ViolationRepository

    private val t0 = LocalDateTime.of(2026, 10, 22, 19, 0, 0)

    private val adminAuthorization = TestTokens.bearer(TestTokens.admin(7L))

    private fun violation(resolvedAt: LocalDateTime? = null) =
        Violation(5L, "INV-1", "10", "CRITICAL", t0, t0, t0, resolvedAt, null, "auto", "{}")

    private fun resolve(id: Long, body: String, authorization: String? = adminAuthorization): ResultActionsDsl =
        mockMvc.post("/api/v1/violations/$id/resolve") {
            authorization?.let { header(HttpHeaders.AUTHORIZATION, it) }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    @Test
    fun 토큰이_없으면_401_A001_봉투다() {
        mockMvc.get("/api/v1/violations").andExpect {
            status { isUnauthorized() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_JSON) }
            jsonPath("$.code") { value("A001") }
            jsonPath("$.message") { value("인증이 필요합니다.") }
            jsonPath("$.data") { value(null) }
        }
    }

    @Test
    fun ADMIN이_아니면_403_A002_봉투다() {
        mockMvc.get("/api/v1/violations") {
            header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.token(3L, "BUYER")))
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("A002") }
            jsonPath("$.message") { value("접근 권한이 없습니다.") }
        }
    }

    @Test
    fun 해결_메모가_비면_400_C001_봉투와_칸_오류다() {
        resolve(5L, """{"resolution_note":" "}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
            jsonPath("$.errors[0].field") { value("resolution_note") }
        }
    }

    @Test
    fun 본문이_JSON이_아니면_400_C001_봉투다() {
        resolve(5L, "not-json").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
        }
    }

    @Test
    fun 없는_위반은_404_CM001_봉투다() {
        whenever(repository.findById(9L)).thenReturn(null)

        resolve(9L, """{"resolution_note":"x"}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("CM001") }
            jsonPath("$.data") { value(null) }
        }
    }

    @Test
    fun 이미_닫힌_위반은_409_CM002_봉투에_지금_위반을_담는다() {
        whenever(repository.findById(5L)).thenReturn(violation(t0))

        resolve(5L, """{"resolution_note":"x"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CM002") }
            jsonPath("$.data.id") { value(5) }
            jsonPath("$.data.resolution_note") { value("auto") }
        }
    }

    @Test
    fun 성공_응답은_봉투_없이_그대로다() {
        whenever(repository.findAll(true)).thenReturn(listOf(violation()))

        mockMvc.get("/api/v1/violations") {
            header(HttpHeaders.AUTHORIZATION, adminAuthorization)
        }.andExpect {
            status { isOk() }
            jsonPath("$[0].inv_id") { value("INV-1") }
        }
    }
}
