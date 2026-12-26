package com.hoppingmall.payment.port

import com.hoppingmall.payment.port.exception.OrderSummaryQueryFailedException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigDecimal
import java.time.Duration

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class OrderSummaryQueryPortContract {

    protected abstract val port: OrderSummaryQueryPort
    protected abstract val callee: QueryCallee
    protected abstract val circuitBreakerRegistry: CircuitBreakerRegistry

    protected abstract fun calleeAnswers(order: OrderSummary)

    protected abstract fun orderIdsAsked(): List<Long>

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @ParameterizedTest
    @CsvSource("30000.00, PAYING, true", "29999.90, PAID, false", "0.01, CANCELLED, false")
    fun 주문이_있으면_주문과_구매자와_소수_둘째_자리까지의_총액과_상태를_그대로_돌려준다(
        totalAmount: BigDecimal,
        status: String,
        awaitingPayment: Boolean
    ) {
        calleeAnswers(OrderSummary(ORDER_ID, BUYER_ID, totalAmount, status))

        val order = port.findOrder(ORDER_ID)

        assertThat(order).isEqualTo(OrderSummary(ORDER_ID, BUYER_ID, totalAmount, status))
        assertThat(order!!.totalAmount.scale()).isEqualTo(2)
        assertThat(order.isAwaitingPayment()).isEqualTo(awaitingPayment)
        assertThat(orderIdsAsked()).containsExactly(ORDER_ID)
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 없는_주문이면_null이고_서킷은_성공으로_센다() {
        callee.saysAbsent()

        repeat(10) { assertThat(port.findOrder(ORDER_ID)).isNull() }

        assertThat(callee.timesAsked()).isEqualTo(10)
        assertRecordedAsSuccess(10)
    }

    @Test
    fun 요청이_잘못됐다는_답은_조회_실패_예외이고_서킷은_세지_않는다() {
        callee.rejectsRequest()

        repeat(10) { assertQueryFails() }

        assertThat(callee.timesAsked()).isEqualTo(10)
        assertNotRecorded()
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_조회_실패_예외이고_서킷이_실패로_센다() {
        callee.rejectsCaller()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽_상태와_부딪힌다는_답은_조회_실패_예외이고_서킷이_실패로_센다() {
        callee.reportsConflict()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽의_내부_오류는_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.fails()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽이_잠시_답할_수_없다고_하면_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.isTemporarilyUnavailable()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽에_닿지_못하면_조회_실패_예외이고_서킷이_한_번_실패로_센다() {
        callee.isUnreachable()

        assertQueryFails()

        assertThat(callee.timesAsked()).isZero()
        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_조회_실패_예외이고_서킷이_한_번_실패로_센다() {
        callee.hangsUp()

        assertQueryFails()

        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_5초_안에_답하지_않으면_조회_실패_예외이고_다시_묻지_않으며_서킷이_느린_실패로_센다() {
        callee.isTooSlow()
        val startedAt = System.nanoTime()

        assertQueryFails()

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(9))
        assertAskedOnceAndRecordedAsFailure()
        assertThat(orderQuery().metrics.numberOfSlowFailedCalls).isEqualTo(1)
    }

    @Test
    fun 읽을_수_없는_답은_조회_실패_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.answersGarbage()

        assertQueryFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 다섯_번_실패하면_서킷이_열리고_그_뒤로는_묻지_않고_같은_조회_실패_예외를_던진다() {
        callee.fails()

        repeat(4) { assertQueryFails() }
        assertRecordedAsFailure(4)

        assertQueryFails()
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.OPEN)

        assertThat(assertQueryFails().cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(callee.timesAsked()).isEqualTo(5)
        assertThat(orderQuery().metrics.numberOfNotPermittedCalls).isEqualTo(1)
    }

    @Test
    fun 서킷은_최근_열_번_가운데_절반이_실패하면_10초_동안_열리고_3초가_넘는_호출을_느리다고_본다() {
        val config = orderQuery().circuitBreakerConfig

        assertThat(config.slidingWindowType).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
        assertThat(config.slidingWindowSize).isEqualTo(10)
        assertThat(config.minimumNumberOfCalls).isEqualTo(5)
        assertThat(config.failureRateThreshold).isEqualTo(50f)
        assertThat(config.waitIntervalFunctionInOpenState.apply(1)).isEqualTo(Duration.ofSeconds(10).toMillis())
        assertThat(config.permittedNumberOfCallsInHalfOpenState).isEqualTo(3)
        assertThat(config.slowCallDurationThreshold).isEqualTo(Duration.ofSeconds(3))
        assertThat(config.slowCallRateThreshold).isEqualTo(80f)
    }

    protected fun assertQueryFails(): Throwable {
        val thrown = catchThrowable { port.findOrder(ORDER_ID) }
        assertThat(thrown).isExactlyInstanceOf(OrderSummaryQueryFailedException::class.java)
        return thrown
    }

    protected fun assertRecordedAsSuccess(calls: Int) {
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(orderQuery().metrics.numberOfSuccessfulCalls).isEqualTo(calls)
        assertThat(orderQuery().metrics.numberOfFailedCalls).isZero()
        assertOtherCircuitBreakersUntouched()
    }

    protected fun assertAskedOnceAndRecordedAsFailure() {
        assertThat(callee.timesAsked()).isEqualTo(1)
        assertRecordedAsFailure(1)
    }

    protected fun assertRecordedAsFailure(calls: Int) {
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(orderQuery().metrics.numberOfFailedCalls).isEqualTo(calls)
        assertThat(orderQuery().metrics.numberOfSuccessfulCalls).isZero()
        assertOtherCircuitBreakersUntouched()
    }

    private fun assertNotRecorded() {
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(orderQuery().metrics.numberOfBufferedCalls).isZero()
        assertThat(orderQuery().metrics.numberOfNotPermittedCalls).isZero()
        assertOtherCircuitBreakersUntouched()
    }

    private fun assertOtherCircuitBreakersUntouched() {
        assertThat(circuitBreakerRegistry.allCircuitBreakers.filter { it.metrics.numberOfBufferedCalls > 0 }.map { it.name })
            .isSubsetOf(CIRCUIT_BREAKER)
    }

    private fun orderQuery(): CircuitBreaker = circuitBreakerRegistry.circuitBreaker(CIRCUIT_BREAKER)

    companion object {
        const val ORDER_ID = 7L
        const val BUYER_ID = 10L
        private const val CIRCUIT_BREAKER = "order-query"
    }
}
