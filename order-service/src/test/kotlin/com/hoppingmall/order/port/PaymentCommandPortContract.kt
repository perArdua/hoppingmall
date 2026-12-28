package com.hoppingmall.order.port

import com.hoppingmall.order.port.CalleeOutcome.ConnectionLost
import com.hoppingmall.order.port.CalleeOutcome.Done
import com.hoppingmall.order.port.CalleeOutcome.Failed
import com.hoppingmall.order.port.CalleeOutcome.NoAnswer
import com.hoppingmall.order.port.CalleeOutcome.Refused
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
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
abstract class PaymentCommandPortContract {

    @Autowired
    protected lateinit var port: PaymentCommandPort

    @Autowired
    @Qualifier("paymentCallee")
    protected lateinit var callee: CommandCallee

    @Autowired
    protected lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    private val breaker: CircuitBreaker get() = circuitBreakerRegistry.circuitBreaker("payment-command")

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        breaker.reset()
    }

    @AfterEach
    fun releaseCallee() = callee.forgetEverything()

    @Test
    fun 취소됐거나_이미_취소된_결제라는_답이면_CANCELLED이고_서킷은_성공으로_센다() {
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, Done)

        assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.CANCELLED)

        val command = callee.received.single()
        assertThat(command.orderId).isEqualTo(ORDER_ID)
        assertThat(command.internalToken).isEqualTo("test-internal-token")
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1))
    }

    @Test
    fun 결제가_없다는_답이면_NOT_FOUND이고_서킷은_성공으로_센다() {
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, Refused(Refusal.PAYMENT_NOT_FOUND))

        assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.NOT_FOUND)

        assertSentAndRecorded(1, BreakerRecord(succeeded = 1))
    }

    @ParameterizedTest
    @EnumSource(Refusal::class, names = ["PAYMENT_IN_PROGRESS", "PAYMENT_NOT_CANCELLABLE"])
    fun 진행_중이거나_취소할_수_없는_결제라는_거절은_FAILED이고_다시_보내지_않으며_창을_채워도_서킷은_세지_않는다(refusal: Refusal) {
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, Refused(refusal))

        repeat(10) { assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.FAILED) }

        assertSentAndRecorded(10, BreakerRecord())
    }

    @Test
    fun 받는_쪽의_다른_충돌은_FAILED이고_서킷이_실패로_센다() {
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, Refused(Refusal.INVALID_STATE))

        assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.FAILED)

        assertSentAndRecorded(1, BreakerRecord(failed = 1))
    }

    @Test
    fun 받는_쪽의_내부_오류와_끊긴_연결은_FAILED이고_다시_보내지_않으며_서킷이_한_번씩_실패로_센다() {
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, Failed, ConnectionLost)

        repeat(2) { assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.FAILED) }

        assertSentAndRecorded(2, BreakerRecord(failed = 2))
    }

    @Test
    fun 답을_5초까지만_기다리고_FAILED이며_다시_보내지_않고_서킷이_느린_실패로_센다() {
        port.cancelPayment(ORDER_ID)
        forgetEarlierCalls()
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, NoAnswer)
        val startedAt = System.nanoTime()

        assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.FAILED)

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_900), Duration.ofMillis(7_000))
        assertSentAndRecorded(1, BreakerRecord(failed = 1, slow = 1))
    }

    @Test
    fun 받는_쪽에_닿지_못하면_FAILED이고_서킷이_한_번_실패로_센다() {
        callee.refusesConnections()

        assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.FAILED)

        assertThat(callee.received).isEmpty()
        assertThat(breaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = 1))
    }

    @Test
    fun 서킷이_열려_있으면_보내지_않고_FAILED다() {
        breaker.transitionToOpenState()

        assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.FAILED)

        assertThat(callee.received).isEmpty()
    }

    private fun assertSentAndRecorded(times: Int, record: BreakerRecord) {
        assertThat(callee.received).hasSize(times)
        assertThat(breaker.record()).isEqualTo(record)
    }

    companion object {
        private const val ORDER_ID = 7L
    }
}
