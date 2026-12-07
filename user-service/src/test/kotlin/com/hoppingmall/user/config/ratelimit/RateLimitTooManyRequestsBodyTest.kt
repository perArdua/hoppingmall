package com.hoppingmall.user.config.ratelimit

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.CommonErrorCode
import com.hoppingmall.user.support.InMemoryRateLimitBuckets
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

@DisplayName("user-service 요청 한도 429 응답 본문")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RateLimitTooManyRequestsBodyTest {

    private val buckets = InMemoryRateLimitBuckets()
    private val interceptor = RateLimitInterceptor(buckets.proxyManager())
    private val objectMapper = ObjectMapper()

    @ParameterizedTest
    @CsvSource("/api/v1/users/login,5", "/api/v1/users/signup,3")
    fun 한도를_넘으면_공통_REQ005_본문과_Retry_After로_막는다(path: String, limit: Int) {
        repeat(limit) { assertThat(call(path).status).isEqualTo(HttpStatus.OK.value()) }

        val response = call(path)

        assertThat(response.status).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value())
        assertThat(response.getHeader("Retry-After")!!.toLong()).isPositive()
        assertThat(MediaType.parseMediaType(response.contentType!!).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue()
        val body = objectMapper.readTree(response.contentAsString)
        assertThat(body.fieldNames().asSequence().toList()).containsExactly("code", "message", "data")
        assertThat(body["code"].asText()).isEqualTo(CommonErrorCode.TOO_MANY_REQUESTS.code)
        assertThat(body["message"].asText()).isEqualTo(CommonErrorCode.TOO_MANY_REQUESTS.message)
        assertThat(body["data"].isNull).isTrue()
    }

    private fun call(path: String): MockHttpServletResponse {
        val request = MockHttpServletRequest("POST", path).apply { remoteAddr = "10.0.0.5" }
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, Any())
        return response
    }
}
