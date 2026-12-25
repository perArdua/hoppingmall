package com.hoppingmall.common.http

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import java.io.IOException

@DisplayName("HTTP 409 가운데 요청에 대한 답인 오류 코드를 가르는 기준")
@DisplayNameGeneration(ReplaceUnderscores::class)
class HttpConflictAnswerPredicateTest {

    private val predicate = HttpConflictAnswerPredicate("PAY013", "RFD014")

    @ParameterizedTest
    @ValueSource(strings = ["PAY013", "RFD014"])
    fun 정해_둔_오류_코드의_409는_요청에_대한_답이다(code: String) {
        assertThat(predicate.test(clientError(HttpStatus.CONFLICT, errorBody(code)))).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["C002", "C003", "S002", "INV009"])
    fun 정해_두지_않은_오류_코드의_409는_요청에_대한_답이_아니다(code: String) {
        assertThat(predicate.test(clientError(HttpStatus.CONFLICT, errorBody(code)))).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "conflict", "{}", """{"code":null}""", """{"code":13}""", """["PAY013"]"""])
    fun 오류_코드를_읽을_수_없는_409는_요청에_대한_답이_아니다(body: String) {
        assertThat(predicate.test(clientError(HttpStatus.CONFLICT, body))).isFalse()
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 401, 403, 404, 429])
    fun 정해_둔_오류_코드라도_409가_아닌_4xx는_이_기준의_대상이_아니다(status: Int) {
        assertThat(predicate.test(clientError(HttpStatus.valueOf(status), errorBody("PAY013")))).isFalse()
    }

    @Test
    fun HTTP_4xx가_아닌_예외는_요청에_대한_답이_아니다() {
        val serverError = HttpServerErrorException.create(
            HttpStatus.INTERNAL_SERVER_ERROR, "", HttpHeaders(), errorBody("PAY013").toByteArray(), Charsets.UTF_8
        )

        assertThat(predicate.test(serverError)).isFalse()
        assertThat(predicate.test(ResourceAccessException("connection reset", IOException("reset")))).isFalse()
        assertThat(predicate.test(IllegalStateException("unexpected"))).isFalse()
    }

    @Test
    fun 다른_예외에_싸인_409는_풀어_보지_않는다() {
        val wrapped = RuntimeException(clientError(HttpStatus.CONFLICT, errorBody("PAY013")))

        assertThat(predicate.test(wrapped)).isFalse()
    }

    @Test
    fun 오류_코드를_하나도_정하지_않으면_어떤_409도_요청에_대한_답이_아니다() {
        assertThat(HttpConflictAnswerPredicate().test(clientError(HttpStatus.CONFLICT, errorBody("PAY013")))).isFalse()
    }

    private fun errorBody(code: String): String = """{"code":"$code","message":"오류","data":null}"""

    private fun clientError(status: HttpStatus, body: String): HttpClientErrorException =
        HttpClientErrorException.create(status, "", HttpHeaders(), body.toByteArray(), Charsets.UTF_8)
}
