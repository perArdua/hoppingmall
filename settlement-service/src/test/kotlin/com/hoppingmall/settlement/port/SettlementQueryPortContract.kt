package com.hoppingmall.settlement.port

import com.hoppingmall.common.BusinessException
import com.hoppingmall.settlement.exception.ServiceCommunicationException
import com.hoppingmall.settlement.exception.ServiceRequestRejectedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import java.time.Duration

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class SettlementQueryPortContract(private val circuitBreakerName: String) {

    protected abstract val callee: QueryCallee
    protected abstract val circuitBreakerRegistry: CircuitBreakerRegistry

    protected abstract fun ask(): Any?

    protected abstract fun calleeAnswersAnything()

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun 요청이_잘못됐다는_답은_요청_거절_예외이고_서킷은_세지_않는다() {
        callee.answersRequestInvalid()

        repeat(5) { assertRejected() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertNotRecorded()
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_요청_거절_예외이고_서킷은_세지_않는다() {
        callee.answersCallerNotTrusted()

        repeat(5) { assertRejected() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertNotRecorded()
    }

    @Test
    fun 받는_쪽의_내부_오류는_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.answersInternalError()

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽이_잠시_답할_수_없다고_하면_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.answersTemporarilyUnavailable()

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽에_닿지_못하면_통신_오류_예외이고_서킷이_한_번_실패로_센다() {
        callee.refusesConnection()

        assertCommunicationFails()

        assertThat(callee.timesAsked()).isZero()
        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_통신_오류_예외이고_서킷이_한_번_실패로_센다() {
        callee.closesConnectionWithoutAnswering()

        assertCommunicationFails()

        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_10초_안에_답하지_않으면_통신_오류_예외이고_다시_묻지_않으며_서킷이_느린_실패로_센다() {
        callee.neverAnswers()
        val startedAt = System.nanoTime()

        assertCommunicationFails()

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(9_500), Duration.ofSeconds(13))
        assertAskedOnceAndRecordedAsFailure()
        assertThat(circuitBreaker().metrics.numberOfSlowFailedCalls).isEqualTo(1)
    }

    @Test
    fun 읽을_수_없는_답은_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.sendsUndecodableBytes()

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽은_요청과_함께_내부_토큰을_받는다() {
        calleeAnswersAnything()

        ask()

        assertThat(callee.internalTokensReceived()).containsExactly(INTERNAL_TOKEN)
    }

    @Test
    fun 세_번_실패하면_서킷이_열리고_그_뒤로는_묻지_않고_같은_통신_오류_예외를_던진다() {
        callee.answersInternalError()

        repeat(2) { assertCommunicationFails() }
        assertRecordedAsFailure(2)

        assertCommunicationFails()
        assertThat(circuitBreaker().state).isEqualTo(CircuitBreaker.State.OPEN)

        assertCommunicationFails()
        assertThat(callee.timesAsked()).isEqualTo(3)
        assertThat(circuitBreaker().metrics.numberOfNotPermittedCalls).isEqualTo(1)
    }

    @Test
    fun 서킷은_최근_다섯_번_가운데_절반이_실패하면_60초_동안_열리고_8초가_넘는_호출을_느리다고_본다() {
        val config = circuitBreaker().circuitBreakerConfig

        assertThat(config.slidingWindowType).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
        assertThat(config.slidingWindowSize).isEqualTo(5)
        assertThat(config.minimumNumberOfCalls).isEqualTo(3)
        assertThat(config.failureRateThreshold).isEqualTo(50f)
        assertThat(config.waitIntervalFunctionInOpenState.apply(1)).isEqualTo(Duration.ofSeconds(60).toMillis())
        assertThat(config.permittedNumberOfCallsInHalfOpenState).isEqualTo(2)
        assertThat(config.slowCallDurationThreshold).isEqualTo(Duration.ofSeconds(8))
        assertThat(config.slowCallRateThreshold).isEqualTo(80f)
    }

    protected fun assertRejected() {
        val thrown = catchThrowable { ask() }
        assertThat(thrown).isExactlyInstanceOf(ServiceRequestRejectedException::class.java)
        assertAnswersWith(thrown, "STL009", HttpStatus.INTERNAL_SERVER_ERROR)
    }

    protected fun assertCommunicationFails() {
        val thrown = catchThrowable { ask() }
        assertThat(thrown).isExactlyInstanceOf(ServiceCommunicationException::class.java)
        assertAnswersWith(thrown, "STL008", HttpStatus.SERVICE_UNAVAILABLE)
    }

    protected fun assertRecordedAsSuccess(calls: Int) {
        assertThat(circuitBreaker().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(circuitBreaker().metrics.numberOfSuccessfulCalls).isEqualTo(calls)
        assertThat(circuitBreaker().metrics.numberOfFailedCalls).isZero()
        assertOtherCircuitBreakersUntouched()
    }

    protected fun assertAskedOnceAndRecordedAsFailure() {
        assertThat(callee.timesAsked()).isEqualTo(1)
        assertRecordedAsFailure(1)
    }

    protected fun assertRecordedAsFailure(calls: Int) {
        assertThat(circuitBreaker().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(circuitBreaker().metrics.numberOfFailedCalls).isEqualTo(calls)
        assertThat(circuitBreaker().metrics.numberOfSuccessfulCalls).isZero()
        assertOtherCircuitBreakersUntouched()
    }

    protected fun assertNotRecorded() {
        assertThat(circuitBreaker().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(circuitBreaker().metrics.numberOfBufferedCalls).isZero()
        assertThat(circuitBreaker().metrics.numberOfNotPermittedCalls).isZero()
        assertOtherCircuitBreakersUntouched()
    }

    private fun assertAnswersWith(thrown: Throwable, code: String, status: HttpStatus) {
        val errorCode = (thrown as BusinessException).errorCode
        assertThat(errorCode.code).isEqualTo(code)
        assertThat(errorCode.status).isEqualTo(status)
    }

    private fun assertOtherCircuitBreakersUntouched() {
        assertThat(circuitBreakerRegistry.allCircuitBreakers.filter { it.metrics.numberOfBufferedCalls > 0 }.map { it.name })
            .isSubsetOf(circuitBreakerName)
    }

    private fun circuitBreaker(): CircuitBreaker = circuitBreakerRegistry.circuitBreaker(circuitBreakerName)

    companion object {
        private const val INTERNAL_TOKEN = "test-internal-token"
    }
}
