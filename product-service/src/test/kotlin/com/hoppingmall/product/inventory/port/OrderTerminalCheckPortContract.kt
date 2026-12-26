package com.hoppingmall.product.inventory.port

import com.hoppingmall.product.inventory.port.OrderTerminalCheckPort.TerminalCheck
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import java.time.Duration

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class OrderTerminalCheckPortContract {

    protected abstract val port: OrderTerminalCheckPort
    protected abstract val callee: QueryCallee
    protected abstract val circuitBreakerRegistry: CircuitBreakerRegistry

    protected abstract fun calleeAnswers(terminalReservationIds: List<String>, cancelledReservationIds: List<String>)

    protected abstract fun reservationIdsAsked(): List<List<String>>

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun 물은_예약_id를_한_번에_보내고_끝난_예약과_취소된_예약을_순서대로_그대로_돌려준다() {
        calleeAnswers(listOf("r-3", "r-1"), listOf("r-3"))

        assertThat(port.check(RESERVATION_IDS)).isEqualTo(TerminalCheck(listOf("r-3", "r-1"), listOf("r-3")))

        assertThat(reservationIdsAsked()).containsExactly(RESERVATION_IDS)
        assertNoCircuitBreakerIsUsed()
    }

    @Test
    fun 예약_id_500개를_한_번에_모두_보내고_500개의_답을_모두_돌려준다() {
        val reservationIds = (1..500).map { "reservation-%04d".format(it) }
        val cancelled = reservationIds.takeLast(250)
        calleeAnswers(reservationIds, cancelled)

        assertThat(port.check(reservationIds)).isEqualTo(TerminalCheck(reservationIds, cancelled))

        assertThat(reservationIdsAsked()).containsExactly(reservationIds)
    }

    @Test
    fun 받는_쪽은_요청과_함께_내부_토큰을_받는다() {
        calleeAnswers(emptyList(), emptyList())

        port.check(RESERVATION_IDS)

        assertThat(callee.internalTokensReceived()).containsExactly(INTERNAL_TOKEN)
    }

    @Test
    fun 끝난_예약이_없으면_두_목록이_모두_빈_목록이다() {
        calleeAnswers(emptyList(), emptyList())

        assertThat(port.check(RESERVATION_IDS)).isEqualTo(TerminalCheck(emptyList(), emptyList()))

        assertThat(callee.timesAsked()).isEqualTo(1)
    }

    @Test
    fun 찾는_것이_없다는_답은_끝난_예약이_없다는_뜻이_아니라_예외이고_다시_묻지_않는다() {
        callee.answersAbsent()

        assertFailsAskingOnce()
    }

    @Test
    fun 요청이_잘못됐다는_답은_예외이고_다시_묻지_않는다() {
        callee.answersRequestInvalid()

        assertFailsAskingOnce()
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_예외이고_다시_묻지_않는다() {
        callee.answersCallerNotTrusted()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽의_내부_오류는_예외이고_다시_묻지_않는다() {
        callee.answersInternalError()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽이_잠시_답할_수_없다고_하면_예외이고_다시_묻지_않는다() {
        callee.answersTemporarilyUnavailable()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽에_닿지_못하면_예외이다() {
        callee.refusesConnection()

        assertFails()

        assertThat(callee.timesAsked()).isZero()
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_예외이고_다시_묻지_않는다() {
        callee.closesConnectionWithoutAnswering()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽이_5초_안에_답하지_않으면_예외이고_다시_묻지_않는다() {
        callee.neverAnswers()
        val startedAt = System.nanoTime()

        assertFailsAskingOnce()

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(7))
    }

    @Test
    fun 읽을_수_없는_답은_예외이고_다시_묻지_않는다() {
        callee.sendsUndecodableBytes()

        assertFailsAskingOnce()
    }

    @Test
    fun 계속_실패해도_서킷이_없어_부를_때마다_묻고_회복하면_바로_답을_돌려준다() {
        callee.answersInternalError()

        repeat(20) { assertFails() }

        assertThat(callee.timesAsked()).isEqualTo(20)
        assertNoCircuitBreakerIsUsed()
        calleeAnswers(listOf("r-1"), emptyList())
        assertThat(port.check(RESERVATION_IDS)).isEqualTo(TerminalCheck(listOf("r-1"), emptyList()))
    }

    protected fun assertFails(): Throwable {
        val thrown = catchThrowable { port.check(RESERVATION_IDS) }
        assertThat(thrown).isInstanceOf(Exception::class.java)
        return thrown
    }

    protected fun assertFailsAskingOnce(): Throwable {
        val thrown = assertFails()
        assertThat(callee.timesAsked()).isEqualTo(1)
        assertNoCircuitBreakerIsUsed()
        return thrown
    }

    private fun assertNoCircuitBreakerIsUsed() {
        assertThat(circuitBreakerRegistry.allCircuitBreakers.filter { it.metrics.numberOfBufferedCalls > 0 }.map { it.name }).isEmpty()
    }

    companion object {
        private const val INTERNAL_TOKEN = "test-internal-token"
        val RESERVATION_IDS = listOf("r-1", "r-2", "r-3")
    }
}
