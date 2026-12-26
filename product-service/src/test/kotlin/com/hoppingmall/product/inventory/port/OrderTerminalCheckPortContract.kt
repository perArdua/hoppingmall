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
    fun 끝난_예약이_없으면_두_목록이_모두_빈_목록이다() {
        calleeAnswers(emptyList(), emptyList())

        assertThat(port.check(RESERVATION_IDS)).isEqualTo(TerminalCheck(emptyList(), emptyList()))

        assertThat(callee.timesAsked()).isEqualTo(1)
    }

    @Test
    fun 찾는_것이_없다는_답은_끝난_예약이_없다는_뜻이_아니라_예외이고_다시_묻지_않는다() {
        callee.saysAbsent()

        assertFailsAskingOnce()
    }

    @Test
    fun 요청이_잘못됐다는_답은_예외이고_다시_묻지_않는다() {
        callee.rejectsRequest()

        assertFailsAskingOnce()
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_예외이고_다시_묻지_않는다() {
        callee.rejectsCaller()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽_상태와_부딪힌다는_답은_예외이고_다시_묻지_않는다() {
        callee.reportsConflict()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽의_내부_오류는_예외이고_다시_묻지_않는다() {
        callee.fails()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽이_잠시_답할_수_없다고_하면_예외이고_다시_묻지_않는다() {
        callee.isTemporarilyUnavailable()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽에_닿지_못하면_예외이다() {
        callee.isUnreachable()

        assertFails()

        assertThat(callee.timesAsked()).isZero()
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_예외이고_다시_묻지_않는다() {
        callee.hangsUp()

        assertFailsAskingOnce()
    }

    @Test
    fun 받는_쪽이_5초_안에_답하지_않으면_예외이고_다시_묻지_않는다() {
        callee.isTooSlow()
        val startedAt = System.nanoTime()

        assertFailsAskingOnce()

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(9))
    }

    @Test
    fun 읽을_수_없는_답은_예외이고_다시_묻지_않는다() {
        callee.answersGarbage()

        assertFailsAskingOnce()
    }

    @Test
    fun 계속_실패해도_서킷이_없어_부를_때마다_묻고_회복하면_바로_답을_돌려준다() {
        callee.fails()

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
        val RESERVATION_IDS = listOf("r-1", "r-2", "r-3")
    }
}
