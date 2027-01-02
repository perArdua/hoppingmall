package com.hoppingmall.settlement.port

import com.hoppingmall.common.BusinessException
import com.hoppingmall.settlement.exception.ServiceCommunicationException
import com.hoppingmall.settlement.exception.ServiceRequestRejectedException
import io.grpc.Status
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.time.Duration

@DisplayName("정산의 gRPC 조회가 상태와 끊긴 연결을 다루는 방법")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcQueryFailureTest {

    private val callee = context.callee
    private val circuitBreakers = context.circuitBreakerRegistry

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        circuitBreakers.allCircuitBreakers.forEach { it.reset() }
    }

    @ParameterizedTest
    @MethodSource("requestAnswers")
    fun 요청에_대한_거절은_요청_거절_예외이고_다시_묻지_않으며_서킷은_세지_않는다(query: SettlementQuery, code: Status.Code) {
        callee.answersStatus(code)

        val thrown = catchThrowable { query.ask(context) }

        assertThat(thrown).isExactlyInstanceOf(ServiceRequestRejectedException::class.java).hasMessageContaining(code.name)
        assertThat((thrown as BusinessException).errorCode.code).isEqualTo("STL009")
        assertThat(callee.timesAsked()).isEqualTo(1)
        assertThat(circuitBreakers.allCircuitBreakers).allSatisfy { assertThat(it.metrics.numberOfBufferedCalls).isZero() }
    }

    @ParameterizedTest
    @MethodSource("calleeFaults")
    fun 받는_쪽의_고장을_뜻하는_상태는_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다(query: SettlementQuery, code: Status.Code) {
        callee.answersStatus(code)

        assertCommunicationFails(query, code)

        assertThat(callee.timesAsked()).isEqualTo(1)
        assertRecorded(query, successes = 0, failures = 1)
    }

    @ParameterizedTest
    @EnumSource
    fun 답을_기다리는_동안_연결이_끊기면_한_번만_묻고_실패하며_다음_조회는_새_연결로_답을_받는다(query: SettlementQuery) {
        callee.closesConnectionWithoutAnswering()

        assertCommunicationFails(query, Status.Code.UNAVAILABLE)

        assertThat(callee.timesAsked()).isEqualTo(1)
        callee.answers(query.bytes)
        assertThat(query.ask(context)).isEqualTo(query.answer)
        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecorded(query, successes = 1, failures = 1)
    }

    @ParameterizedTest
    @EnumSource
    fun 답을_보내다_연결이_끊기면_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다(query: SettlementQuery) {
        callee.breaksOffWhileAnswering(query.bytes)

        assertCommunicationFails(query, Status.Code.UNAVAILABLE)

        assertThat(callee.timesAsked()).isEqualTo(1)
        assertRecorded(query, successes = 0, failures = 1)
    }

    @ParameterizedTest
    @EnumSource
    fun 쉬던_연결이_끊겨_있었으면_다음_조회는_오류_없이_새_연결로_답을_받는다(query: SettlementQuery) {
        callee.answers(query.bytes)
        assertThat(query.ask(context)).isEqualTo(query.answer)

        callee.closesIdleConnection()

        assertThat(query.ask(context)).isEqualTo(query.answer)
        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecorded(query, successes = 2, failures = 0)
    }

    @ParameterizedTest
    @EnumSource
    fun 받는_쪽이_새_인스턴스로_바뀌어도_다음_조회는_오류_없이_새_연결로_답을_받는다(query: SettlementQuery) {
        callee.answers(query.bytes)
        assertThat(query.ask(context)).isEqualTo(query.answer)

        callee.restartsGracefully()

        assertThat(query.ask(context)).isEqualTo(query.answer)
        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecorded(query, successes = 2, failures = 0)
    }

    @ParameterizedTest
    @EnumSource
    fun 연결을_거절당하면_기한까지_기다리지_않고_바로_실패한다(query: SettlementQuery) {
        callee.refusesConnection()

        assertCommunicationFails(query, Status.Code.UNAVAILABLE)

        assertThat(callee.timesAsked()).isZero()
        assertRecorded(query, successes = 0, failures = 1)
    }

    @Test
    fun 연결을_기다리는_시간도_10초_안에_들고_지나면_통신_오류_예외이다() {
        val startedAt = System.nanoTime()

        val thrown = catchThrowable { context.sellersBehindSilentAddress().findByUserId(10) }

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(9_500), Duration.ofSeconds(13))
        assertThat(thrown).isExactlyInstanceOf(ServiceCommunicationException::class.java)
            .hasMessageContaining(Status.Code.DEADLINE_EXCEEDED.name)
        assertRecorded(SettlementQuery.SELLER, successes = 0, failures = 1)
    }

    private fun assertCommunicationFails(query: SettlementQuery, code: Status.Code) {
        val thrown = catchThrowable { query.ask(context) }

        assertThat(thrown).isExactlyInstanceOf(ServiceCommunicationException::class.java).hasMessageContaining(code.name)
        assertThat((thrown as BusinessException).errorCode.code).isEqualTo("STL008")
    }

    private fun assertRecorded(query: SettlementQuery, successes: Int, failures: Int) {
        val metrics = circuitBreakers.circuitBreaker(query.circuitBreaker).metrics
        assertThat(metrics.numberOfSuccessfulCalls).isEqualTo(successes)
        assertThat(metrics.numberOfFailedCalls).isEqualTo(failures)
        assertThat(circuitBreakers.allCircuitBreakers.sumOf { it.metrics.numberOfBufferedCalls }).isEqualTo(successes + failures)
    }

    companion object {
        private val REQUEST_ANSWERS = setOf(
            Status.Code.INVALID_ARGUMENT,
            Status.Code.NOT_FOUND,
            Status.Code.ALREADY_EXISTS,
            Status.Code.PERMISSION_DENIED,
            Status.Code.FAILED_PRECONDITION,
            Status.Code.ABORTED,
            Status.Code.OUT_OF_RANGE,
            Status.Code.UNAUTHENTICATED
        )
        private lateinit var context: GrpcSettlementQueryContext

        @JvmStatic
        fun requestAnswers(): List<Arguments> = SettlementQuery.entries.flatMap { query ->
            REQUEST_ANSWERS
                .filterNot { query == SettlementQuery.SELLER && it == Status.Code.NOT_FOUND }
                .map { arguments(query, it) }
        }

        @JvmStatic
        fun calleeFaults(): List<Arguments> = SettlementQuery.entries.flatMap { query ->
            (Status.Code.entries - REQUEST_ANSWERS - Status.Code.OK).map { arguments(query, it) }
        }

        @JvmStatic
        @BeforeAll
        fun startContext() {
            context = GrpcSettlementQueryContext()
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
        }
    }
}
