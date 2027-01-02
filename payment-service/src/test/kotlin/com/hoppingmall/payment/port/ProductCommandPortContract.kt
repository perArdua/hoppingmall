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
import java.math.BigDecimal
import java.time.Duration

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@DirtiesContext
abstract class ProductCommandPortContract {

    @Autowired
    protected lateinit var inventoryPort: InventoryCommandPort

    @Autowired
    protected lateinit var statisticsPort: ProductStatisticsPort

    @Autowired
    @Qualifier("productCallee")
    protected lateinit var callee: CommandCallee

    @Autowired
    @Qualifier("productFailureReader")
    protected lateinit var failureReader: PortFailureReader

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    enum class Command(val kind: CommandKind, val breakerName: String) {
        INCREASE(CommandKind.INCREASE_STOCK, "inventory-command"),
        STATS(CommandKind.ADD_REFUND_STATS, "product-statistics-command"),
        STATS_WITH_PRICE(CommandKind.ADD_REFUND_STATS, "product-statistics-command")
    }

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @AfterEach
    fun releaseCallee() = callee.forgetEverything()

    @Test
    fun 재고_증가는_상품과_수량과_요청_키를_그대로_한_번_보내고_서킷은_성공으로_센다() {
        send(Command.INCREASE)

        assertThat(callee.received).containsExactly(
            ReceivedCommand(CommandKind.INCREASE_STOCK, 101L, quantity = 3, requestKey = "key-1", internalToken = "test-internal-token")
        )
        assertThat(breakerOf(Command.INCREASE).record()).isEqualTo(BreakerRecord(succeeded = 1))
    }

    @Test
    fun 환불_통계는_금액과_요청_키를_보내고_정가는_있을_때만_싣는다() {
        send(Command.STATS)
        send(Command.STATS_WITH_PRICE)

        val withoutPrice = ReceivedCommand(
            CommandKind.ADD_REFUND_STATS, 101L, quantity = 3, amount = BigDecimal("27000.50"), requestKey = "key-1-stat",
            internalToken = "test-internal-token"
        )
        assertThat(callee.received).containsExactly(withoutPrice, withoutPrice.copy(productPrice = callee.received.last().productPrice))
        assertThat(callee.received.last().productPrice).isEqualByComparingTo("10000.00")
        assertThat(breakerOf(Command.STATS).record()).isEqualTo(BreakerRecord(succeeded = 2))
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 없는_재고와_잘못된_요청이라는_거절은_이유_코드를_주고_다시_보내지_않으며_창을_채워도_서킷은_세지_않는다(command: Command) {
        val refusals = listOf(
            Refusal.INVENTORY_NOT_FOUND, Refusal.INVALID_STOCK_CHANGE_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_REQUEST
        )

        repeat(3) {
            refusals.forEach { refusal ->
                callee.willAnswer(command.kind, Refused(refusal))
                assertFails(command, PortFailure(FailureKind.REFUSED, refusal.code))
            }
        }

        assertSentAndRecorded(command, 12, BreakerRecord())
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 혼잡과_저장_충돌이라는_거절은_이유_코드를_주고_다시_보내지_않으며_서킷이_실패로_센다(command: Command) {
        val refusals = listOf(Refusal.BUSY, Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE)

        refusals.forEach { refusal ->
            callee.willAnswer(command.kind, Refused(refusal))
            assertFails(command, PortFailure(FailureKind.REFUSED, refusal.code))
        }

        assertSentAndRecorded(command, 3, BreakerRecord(failed = 3))
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 받는_쪽의_내부_오류와_끊긴_연결은_다시_보내지_않고_서킷이_한_번씩_실패로_센다(command: Command) {
        callee.willAnswer(command.kind, Failed, TemporarilyUnavailable, ConnectionLost)

        assertFails(command, PortFailure(FailureKind.FAILED))
        assertFails(command, PortFailure(FailureKind.FAILED))
        assertFails(command, PortFailure(FailureKind.UNREACHABLE))

        assertSentAndRecorded(command, 3, BreakerRecord(failed = 3))
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 답을_5초까지만_기다리고_다시_보내지_않으며_서킷이_느린_실패로_센다(command: Command) {
        send(command)
        forgetEarlierCalls()
        callee.willAnswer(command.kind, NoAnswer, Done)
        val startedAt = System.nanoTime()

        assertFails(command, PortFailure(FailureKind.UNREACHABLE))

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(4_900), Duration.ofMillis(7_000))
        assertSentAndRecorded(command, 1, BreakerRecord(failed = 1, slow = 1))
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 받는_쪽에_닿지_못하면_서킷이_한_번_실패로_센다(command: Command) {
        callee.refusesConnections()

        assertFails(command, PortFailure(FailureKind.UNREACHABLE))

        assertThat(callee.received).isEmpty()
        assertThat(breakerOf(command).record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = 1))
    }

    @Test
    fun 재고와_통계는_서킷을_따로_쓰고_정가가_있는_통계와_없는_통계는_같은_서킷을_쓴다() {
        callee.willAnswer(CommandKind.INCREASE_STOCK, Failed)
        repeat(FAILURES_TO_OPEN) { assertFails(Command.INCREASE, PortFailure(FailureKind.FAILED)) }

        assertFails(Command.INCREASE, PortFailure(FailureKind.NOT_PERMITTED))
        send(Command.STATS)
        breakerOf(Command.STATS).reset()

        callee.willAnswer(CommandKind.ADD_REFUND_STATS, Failed)
        repeat(FAILURES_TO_OPEN) { assertFails(Command.STATS, PortFailure(FailureKind.FAILED)) }
        assertFails(Command.STATS_WITH_PRICE, PortFailure(FailureKind.NOT_PERMITTED))

        assertThat(callee.received).hasSize(FAILURES_TO_OPEN * 2 + 1)
    }

    protected fun breakerOf(command: Command): CircuitBreaker = circuitBreakerRegistry.circuitBreaker(command.breakerName)

    protected fun send(command: Command) {
        when (command) {
            Command.INCREASE -> inventoryPort.increaseStock(101L, 3, "key-1")
            Command.STATS -> statisticsPort.incrementRefundStats(101L, 3L, BigDecimal("27000.50"), "key-1-stat")
            Command.STATS_WITH_PRICE ->
                statisticsPort.incrementRefundStats(101L, 3L, BigDecimal("27000.50"), BigDecimal("10000.00"), "key-1-stat")
        }
    }

    protected fun assertFails(command: Command, expected: PortFailure) {
        val thrown = catchThrowable { send(command) }
        assertThat(thrown).`as`("%s 실패", command).isNotNull()
        assertThat(failureReader.read(thrown)).isEqualTo(expected)
    }

    protected fun assertSentAndRecorded(command: Command, times: Int, record: BreakerRecord) {
        assertThat(callee.received).hasSize(times)
        assertThat(breakerOf(command).record()).isEqualTo(record)
    }

    companion object {
        private const val FAILURES_TO_OPEN = 5
    }
}
