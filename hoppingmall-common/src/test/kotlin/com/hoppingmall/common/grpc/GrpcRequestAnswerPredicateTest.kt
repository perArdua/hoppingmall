package com.hoppingmall.common.grpc

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

@DisplayName("gRPC 상태 가운데 요청에 대한 답을 가르는 기준")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcRequestAnswerPredicateTest {

    private val predicate = GrpcRequestAnswerPredicate()

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["INVALID_ARGUMENT", "NOT_FOUND", "ALREADY_EXISTS", "PERMISSION_DENIED", "FAILED_PRECONDITION", "ABORTED", "OUT_OF_RANGE", "UNAUTHENTICATED"]
    )
    fun 대상_서비스가_요청을_보고_내린_답은_요청에_대한_답이다(code: Status.Code) {
        assertThat(predicate.test(StatusRuntimeException(code.toStatus()))).isTrue()
        assertThat(predicate.test(StatusException(code.toStatus()))).isTrue()
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["OK", "CANCELLED", "UNKNOWN", "DEADLINE_EXCEEDED", "RESOURCE_EXHAUSTED", "UNIMPLEMENTED", "INTERNAL", "UNAVAILABLE", "DATA_LOSS"]
    )
    fun 대상_서비스나_연결의_상태를_말하는_것은_요청에_대한_답이_아니다(code: Status.Code) {
        assertThat(predicate.test(StatusRuntimeException(code.toStatus()))).isFalse()
        assertThat(predicate.test(StatusException(code.toStatus()))).isFalse()
    }

    @Test
    fun 모든_gRPC_상태가_둘_중_한쪽으로_정해져_있다() {
        val decided = GrpcRequestAnswerPredicate.REQUEST_ANSWER_CODES + NOT_REQUEST_ANSWER_CODES

        assertThat(decided).containsExactlyInAnyOrder(*Status.Code.values())
        assertThat(GrpcRequestAnswerPredicate.REQUEST_ANSWER_CODES).doesNotContainAnyElementsOf(NOT_REQUEST_ANSWER_CODES)
    }

    @Test
    fun gRPC_상태가_아닌_예외는_요청에_대한_답이_아니다() {
        assertThat(predicate.test(IOException("connection reset"))).isFalse()
        assertThat(predicate.test(IllegalStateException("unexpected"))).isFalse()
    }

    @Test
    fun 다른_예외에_싸인_gRPC_상태는_풀어_보지_않는다() {
        val wrapped = RuntimeException(StatusRuntimeException(Status.NOT_FOUND))

        assertThat(predicate.test(wrapped)).isFalse()
    }

    companion object {
        private val NOT_REQUEST_ANSWER_CODES = setOf(
            Status.Code.OK,
            Status.Code.CANCELLED,
            Status.Code.UNKNOWN,
            Status.Code.DEADLINE_EXCEEDED,
            Status.Code.RESOURCE_EXHAUSTED,
            Status.Code.UNIMPLEMENTED,
            Status.Code.INTERNAL,
            Status.Code.UNAVAILABLE,
            Status.Code.DATA_LOSS
        )
    }
}
