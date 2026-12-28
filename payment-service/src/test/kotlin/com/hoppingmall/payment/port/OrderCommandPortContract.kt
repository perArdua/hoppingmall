package com.hoppingmall.payment.port

import com.hoppingmall.payment.port.CalleeOutcome.ConnectionLost
import com.hoppingmall.payment.port.CalleeOutcome.Done
import com.hoppingmall.payment.port.CalleeOutcome.Failed
import com.hoppingmall.payment.port.CalleeOutcome.NoAnswer
import com.hoppingmall.payment.port.CalleeOutcome.Refused
import com.hoppingmall.payment.port.CalleeOutcome.TemporarilyUnavailable
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.test.annotation.DirtiesContext
import java.time.Duration

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@DirtiesContext
abstract class OrderCommandPortContract {

    @Autowired
    protected lateinit var port: OrderCommandPort

    @Autowired
    @Qualifier("orderCallee")
    protected lateinit var callee: CommandCallee

    @Autowired
    @Qualifier("orderFailureReader")
    protected lateinit var failureReader: PortFailureReader

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    protected val breaker: CircuitBreaker get() = circuitBreakerRegistry.circuitBreaker("order-command")

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        breaker.reset()
    }

    @AfterEach
    fun releaseCallee() = callee.forgetEverything()

    @Test
    fun 닫았거나_이미_닫힌_주문이라는_답이면_true이고_서킷은_성공으로_센다() {
        callee.willAnswer(CommandKind.CLOSE_ORDER, Done)

        assertThat(port.cancelOrder(ORDER_ID)).isTrue()

        assertThat(callee.received)
            .containsExactly(ReceivedCommand(CommandKind.CLOSE_ORDER, ORDER_ID, internalToken = "test-internal-token"))
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1))
    }

    @ParameterizedTest
    @EnumSource(Refusal::class, names = ["ORDER_NOT_FOUND", "REFUND_NOT_COMPLETED", "ORDER_NOT_CLOSABLE"])
    fun 닫을_수_없다는_거절은_이유_코드를_주고_다시_보내지_않으며_창을_채워도_서킷은_세지_않는다(refusal: Refusal) {
        callee.willAnswer(CommandKind.CLOSE_ORDER, Refused(refusal))

        repeat(10) { assertFails(PortFailure(FailureKind.REFUSED, refusal.code)) }

        assertSentAndRecorded(10, BreakerRecord())
    }

    @Test
    fun 받는_쪽의_다른_충돌은_이유_코드를_주고_서킷이_실패로_센다() {
        callee.willAnswer(CommandKind.CLOSE_ORDER, Refused(Refusal.INVALID_STATE))

        assertFails(PortFailure(FailureKind.REFUSED, "C002"))

        assertSentAndRecorded(1, BreakerRecord(failed = 1))
    }

    @Test
    fun 받는_쪽의_내부_오류와_끊긴_연결은_다시_보내지_않고_서킷이_한_번씩_실패로_센다() {
        callee.willAnswer(CommandKind.CLOSE_ORDER, Failed, TemporarilyUnavailable, ConnectionLost)

        assertFails(PortFailure(FailureKind.FAILED))
        assertFails(PortFailure(FailureKind.FAILED))
        assertFails(PortFailure(FailureKind.UNREACHABLE))

        assertSentAndRecorded(3, BreakerRecord(failed = 3))
    }

    @Test
    fun 답을_5초까지만_기다리고_다시_보내지_않으며_서킷이_느린_실패로_센다() {
        port.cancelOrder(ORDER_ID)
        forgetEarlierCalls()
        callee.willAnswer(CommandKind.CLOSE_ORDER, NoAnswer, Done)
        val startedAt = System.nanoTime()

        assertFails(PortFailure(FailureKind.UNREACHABLE))

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_900), Duration.ofMillis(7_000))
        assertSentAndRecorded(1, BreakerRecord(failed = 1, slow = 1))
    }

    @Test
    fun 받는_쪽에_닿지_못하거나_서킷이_열려_있으면_요청이_가지_않고_예외다() {
        callee.refusesConnections()
        assertFails(PortFailure(FailureKind.UNREACHABLE))
        assertThat(breaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = 1))
        callee.forgetEverything()

        breaker.transitionToOpenState()
        assertFails(PortFailure(FailureKind.NOT_PERMITTED))

        assertThat(callee.received).isEmpty()
    }

    protected fun assertFails(expected: PortFailure) {
        val thrown = catchThrowable { port.cancelOrder(ORDER_ID) }
        assertThat(thrown).isNotNull()
        assertThat(failureReader.read(thrown)).isEqualTo(expected)
    }

    protected fun assertSentAndRecorded(times: Int, record: BreakerRecord) {
        assertThat(callee.received).hasSize(times)
        assertThat(breaker.record()).isEqualTo(record)
    }

    companion object {
        private const val ORDER_ID = 7L
    }
}
