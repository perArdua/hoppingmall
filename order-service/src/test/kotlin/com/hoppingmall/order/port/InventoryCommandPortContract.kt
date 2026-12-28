package com.hoppingmall.order.port

import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.port.CalleeOutcome.Confirmed
import com.hoppingmall.order.port.CalleeOutcome.ConnectionLost
import com.hoppingmall.order.port.CalleeOutcome.Done
import com.hoppingmall.order.port.CalleeOutcome.Failed
import com.hoppingmall.order.port.CalleeOutcome.NoAnswer
import com.hoppingmall.order.port.CalleeOutcome.NoContent
import com.hoppingmall.order.port.CalleeOutcome.Refused
import com.hoppingmall.order.port.CalleeOutcome.Reserved
import com.hoppingmall.order.port.CalleeOutcome.TemporarilyUnavailable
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
abstract class InventoryCommandPortContract {

    @Autowired
    protected lateinit var port: InventoryCommandPort

    @Autowired
    @Qualifier("inventoryCallee")
    protected lateinit var callee: CommandCallee

    @Autowired
    protected lateinit var failureReader: PortFailureReader

    @Autowired
    protected lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    protected val breaker: CircuitBreaker get() = circuitBreakerRegistry.circuitBreaker("inventory-command")

    @BeforeEach
    fun forgetEarlierCalls() {
        callee.forgetEverything()
        breaker.reset()
        IdempotencyRequestContext.clear()
    }

    @AfterEach
    fun closeRequest() {
        IdempotencyRequestContext.clear()
        callee.forgetEverything()
    }

    enum class Command(val kind: CommandKind) {
        RESERVE(CommandKind.RESERVE),
        CONFIRM(CommandKind.CONFIRM),
        CANCEL(CommandKind.CANCEL),
        CANCEL_CONFIRMED(CommandKind.CANCEL_CONFIRMED),
        INCREASE(CommandKind.INCREASE)
    }

    @Test
    fun 예약하면_상품마다_예약_id를_돌려주고_한_번만_보내며_서킷은_성공으로_센다() {
        callee.willAnswer(CommandKind.RESERVE, Reserved(mapOf(100L to "rsv-1", 200L to "rsv-2")))

        val reserved = port.batchReserveStock(listOf(100L to 2, 200L to 3))

        assertThat(reserved).isEqualTo(mapOf(100L to "rsv-1", 200L to "rsv-2"))
        assertThat(callee.received.single().items).containsExactly(100L to 2, 200L to 3)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1))
    }

    @Test
    fun 예약은_받는_쪽에_5초_안에_끝내라고_알린다() {
        port.batchReserveStock(ITEMS)

        assertBudgetsOfFiveSeconds()
    }

    @Test
    fun 모든_명령은_내부_서비스임을_알리는_토큰을_싣는다() {
        Command.entries.forEach { send(it) }

        assertThat(callee.received.map { it.kind }).containsExactlyElementsOf(Command.entries.map { it.kind })
        assertThat(callee.received.map { it.internalToken }).containsOnly("test-internal-token")
    }

    @Test
    fun 구매자의_요청이_열려_있으면_그_선점_키를_예약_요청_키로_보내고_다시_불러도_같은_키다() {
        openBuyerRequest("claim-key")

        val first = port.batchReserveStock(ITEMS)
        val second = port.batchReserveStock(ITEMS)

        assertThat(callee.received.map { it.requestKey }).containsExactly("claim-key", "claim-key")
        assertThat(second).isEqualTo(first)
    }

    @Test
    fun 구매자의_요청이_없으면_부를_때마다_새_예약_요청_키를_만든다() {
        repeat(2) { port.batchReserveStock(ITEMS) }

        assertThat(callee.received.map { it.requestKey }).doesNotContainNull().doesNotHaveDuplicates().allMatch { it!!.isNotBlank() }
    }

    @ParameterizedTest
    @EnumSource(
        Refusal::class,
        names = ["SOLD_OUT", "BUSY", "BUDGET_EXCEEDED", "REQUEST_KEY_REUSED", "INVALID_QUANTITY", "MALFORMED_REQUEST_KEY", "INVENTORY_NOT_FOUND", "MALFORMED_REQUEST"]
    )
    fun 예약을_거절하면_이유_코드를_읽을_수_있고_다시_보내지_않으며_창을_채워도_서킷은_세지_않는다(refusal: Refusal) {
        callee.willAnswer(CommandKind.RESERVE, Refused(refusal))

        repeat(WINDOW) { assertFails(Command.RESERVE, PortFailure(FailureKind.REFUSED, refusal.code)) }

        assertThat(callee.received).hasSize(WINDOW)
        assertThat(breaker.record()).isEqualTo(BreakerRecord())
    }

    @ParameterizedTest
    @EnumSource(Refusal::class, names = ["INVALID_STATE", "DUPLICATE_RESOURCE"])
    fun 받는_쪽의_저장_충돌은_이유_코드를_읽을_수_있고_다시_보내지_않으며_서킷이_실패로_센다(refusal: Refusal) {
        Command.entries.forEach { command ->
            startOver()
            callee.willAnswer(command.kind, Refused(refusal))

            assertFails(command, PortFailure(FailureKind.REFUSED, refusal.code))

            assertSentAndRecorded(1, BreakerRecord(failed = 1))
        }
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 받는_쪽의_내부_오류는_다시_보내지_않고_서킷이_실패로_센다(command: Command) {
        callee.willAnswer(command.kind, Failed, TemporarilyUnavailable)

        repeat(2) { assertFails(command, PortFailure(FailureKind.FAILED)) }

        assertSentAndRecorded(2, BreakerRecord(failed = 2))
    }

    @ParameterizedTest
    @EnumSource(Command::class, names = ["RESERVE", "CONFIRM"])
    fun 내용_없는_답은_성공으로_보지_않고_다시_보내지_않으며_서킷이_실패로_센다(command: Command) {
        callee.willAnswer(command.kind, NoContent)

        assertFails(command, PortFailure(FailureKind.NO_CONTENT))

        assertSentAndRecorded(1, BreakerRecord(failed = 1))
    }

    @Test
    fun 예약의_첫_연결이_끊기면_같은_키와_내용으로_한_번_더_보내고_서킷은_성공_한_번으로_센다() {
        callee.willAnswer(CommandKind.RESERVE, ConnectionLost, Reserved(mapOf(100L to "rsv-1")))

        assertThat(port.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))

        assertResentAsIs()
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1))
    }

    @Test
    fun 예약의_첫_답이_시간_안에_없으면_같은_키와_내용과_새_5초로_한_번_더_보내고_서킷은_느린_성공_한_번으로_센다() {
        connectBeforeTiming()
        callee.willAnswer(CommandKind.RESERVE, NoAnswer, Reserved(mapOf(100L to "rsv-1")))

        val elapsed = timed { assertThat(port.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1")) }

        assertThat(elapsed).isBetween(Duration.ofMillis(5_900), Duration.ofMillis(6_900))
        assertResentAsIs()
        assertBudgetsOfFiveSeconds()
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1, slow = 1))
    }

    @Test
    fun 다시_보낸_예약이_거절되면_그_이유_코드를_주고_서킷은_세지_않는다() {
        callee.willAnswer(CommandKind.RESERVE, ConnectionLost, Refused(Refusal.SOLD_OUT))

        assertFails(Command.RESERVE, PortFailure(FailureKind.REFUSED, Refusal.SOLD_OUT.code))

        assertResentAsIs()
        assertThat(breaker.record()).isEqualTo(BreakerRecord())
    }

    @Test
    fun 예약_연결이_두_번_다_끊기면_더_보내지_않고_서킷은_실패_한_번으로_센다() {
        callee.willAnswer(CommandKind.RESERVE, ConnectionLost)

        assertFails(Command.RESERVE, PortFailure(FailureKind.UNREACHABLE))

        assertResentAsIs()
        assertThat(breaker.record()).isEqualTo(BreakerRecord(failed = 1))
    }

    @Test
    fun 예약의_답이_끝내_없으면_6초씩_두_번만_기다리고_포기하며_서킷은_느린_실패_한_번으로_센다() {
        connectBeforeTiming()
        callee.willAnswer(CommandKind.RESERVE, NoAnswer)

        val elapsed = timed { assertFails(Command.RESERVE, PortFailure(FailureKind.UNREACHABLE)) }

        assertThat(elapsed).isBetween(Duration.ofMillis(11_900), Duration.ofMillis(13_500))
        assertResentAsIs()
        assertThat(breaker.record()).isEqualTo(BreakerRecord(failed = 1, slow = 1))
    }

    @ParameterizedTest
    @EnumSource(Command::class, names = ["RESERVE", "CANCEL", "CANCEL_CONFIRMED", "INCREASE"])
    fun 받는_쪽에_닿지_못하면_서킷은_실패_한_번으로_센다(command: Command) {
        callee.refusesConnections()

        assertFails(command, PortFailure(FailureKind.UNREACHABLE))

        assertThat(callee.received).isEmpty()
        assertThat(breaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = 1))
    }

    @Test
    fun 알린_5초보다_조금_늦은_예약의_답도_받아들이고_서킷은_느린_성공으로_센다() {
        callee.willAnswer(CommandKind.RESERVE, CalleeOutcome.late(Duration.ofMillis(5_200), Reserved(mapOf(100L to "rsv-1"))))

        assertThat(port.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))

        assertSentAndRecorded(1, BreakerRecord(succeeded = 1, slow = 1))
    }

    @Test
    fun 서킷은_3초를_넘긴_답만_느린_것으로_세고_열_번_가운데_여덟_번이_느리면_열린다() {
        callee.willAnswer(
            CommandKind.RESERVE,
            CalleeOutcome.late(Duration.ofMillis(1_500), Reserved(mapOf(100L to "rsv-1"))),
            CalleeOutcome.late(Duration.ofMillis(3_200), Reserved(mapOf(100L to "rsv-1")))
        )

        port.batchReserveStock(ITEMS)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1))
        port.batchReserveStock(ITEMS)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 2, slow = 1))

        assertThat(breaker.circuitBreakerConfig.slowCallDurationThreshold).isEqualTo(Duration.ofSeconds(3))
        assertThat(breaker.circuitBreakerConfig.slowCallRateThreshold).isEqualTo(80f)
        assertThat(breaker.circuitBreakerConfig.slidingWindowSize).isEqualTo(WINDOW)
    }

    @Test
    fun 확정_결과를_그대로_돌려주고_한_번만_보내며_서킷은_성공으로_센다() {
        callee.willAnswer(CommandKind.CONFIRM, Confirmed(true), Confirmed(false))

        assertThat(port.confirmReservations(RESERVATIONS)).isTrue()
        assertThat(port.confirmReservations(RESERVATIONS)).isFalse()

        assertThat(callee.received.map { it.reservationIds }).containsExactly(RESERVATIONS, RESERVATIONS)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 2))
    }

    @Test
    fun 확정은_연결이_끊길_때만_세_번까지_보내고_서킷은_보낼_때마다_센다() {
        callee.willAnswer(CommandKind.CONFIRM, ConnectionLost, ConnectionLost, Confirmed(true))

        assertThat(port.confirmReservations(RESERVATIONS)).isTrue()

        assertThat(callee.received.map { it.reservationIds }).containsExactly(RESERVATIONS, RESERVATIONS, RESERVATIONS)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1, failed = 2))
    }

    @Test
    fun 확정_연결이_계속_끊기다_서킷이_열리면_남은_재시도는_보내지_않는다() {
        callee.willAnswer(CommandKind.CONFIRM, ConnectionLost)

        assertFails(Command.CONFIRM, PortFailure(FailureKind.UNREACHABLE))
        assertSentAndRecorded(3, BreakerRecord(failed = 3))
        assertFails(Command.CONFIRM, PortFailure(FailureKind.NOT_PERMITTED))

        assertSentAndRecorded(5, BreakerRecord(failed = 5))
        assertThat(breaker.state).isEqualTo(CircuitBreaker.State.OPEN)
    }

    @Test
    fun 확정의_답이_없으면_6초를_기다린_뒤_다시_보내고_서킷은_기다린_것을_느린_실패로_센다() {
        connectBeforeTiming()
        callee.willAnswer(CommandKind.CONFIRM, NoAnswer, Confirmed(true))

        val elapsed = timed { assertThat(port.confirmReservations(RESERVATIONS)).isTrue() }

        assertThat(elapsed).isBetween(Duration.ofMillis(5_900), Duration.ofMillis(7_400))
        assertThat(callee.received.map { it.reservationIds }).containsExactly(RESERVATIONS, RESERVATIONS)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 1, failed = 1, slow = 1))
    }

    @ParameterizedTest
    @EnumSource(Command::class, names = ["CONFIRM", "CANCEL", "CANCEL_CONFIRMED", "INCREASE"])
    fun 혼잡과_잘못된_요청과_없는_재고라는_거절은_이유_코드를_주고_다시_보내지_않으며_서킷은_세지_않는다(command: Command) {
        val refusals = listOf(Refusal.BUSY, Refusal.MALFORMED_REQUEST, Refusal.INVENTORY_NOT_FOUND, Refusal.INVALID_QUANTITY, Refusal.MISSING_INCREASE_KEY)

        refusals.forEach {
            callee.willAnswer(command.kind, Refused(it))
            assertFails(command, PortFailure(FailureKind.REFUSED, it.code))
        }

        assertSentAndRecorded(refusals.size, BreakerRecord())
    }

    @Test
    fun 예약_취소와_확정된_예약_취소는_예약_id를_그대로_한_번_보내고_서킷은_성공으로_센다() {
        port.cancelReservations(RESERVATIONS)
        port.cancelConfirmedReservations(RESERVATIONS)

        assertThat(callee.received.map { it.kind to it.reservationIds })
            .containsExactly(CommandKind.CANCEL to RESERVATIONS, CommandKind.CANCEL_CONFIRMED to RESERVATIONS)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 2))
    }

    @Test
    fun 재고_증가는_상품과_수량과_요청_키를_그대로_보내고_다시_불러도_같은_키다() {
        repeat(2) { port.increaseStock(100L, 3, "order-1-item-10-restore") }

        assertThat(callee.received.map { it.items.single() to it.requestKey })
            .containsExactly((100L to 3) to "order-1-item-10-restore", (100L to 3) to "order-1-item-10-restore")
        assertThat(breaker.record()).isEqualTo(BreakerRecord(succeeded = 2))
    }

    @ParameterizedTest
    @EnumSource(Command::class, names = ["CANCEL", "CANCEL_CONFIRMED", "INCREASE"])
    fun 취소와_증가는_연결이_끊겨도_다시_보내지_않고_서킷이_실패로_센다(command: Command) {
        callee.willAnswer(command.kind, ConnectionLost, Done)

        assertFails(command, PortFailure(FailureKind.UNREACHABLE))

        assertSentAndRecorded(1, BreakerRecord(failed = 1))
    }

    @ParameterizedTest
    @EnumSource(Command::class, names = ["CANCEL", "CANCEL_CONFIRMED", "INCREASE"])
    fun 취소와_증가는_답을_6초까지만_기다리고_다시_보내지_않으며_서킷이_느린_실패로_센다(command: Command) {
        connectBeforeTiming()
        callee.willAnswer(command.kind, NoAnswer)

        val elapsed = timed { assertFails(command, PortFailure(FailureKind.UNREACHABLE)) }

        assertThat(elapsed).isBetween(Duration.ofMillis(5_900), Duration.ofMillis(6_900))
        assertSentAndRecorded(1, BreakerRecord(failed = 1, slow = 1))
    }

    @Test
    fun 다섯_번_이어서_실패하면_서킷이_열려_어떤_명령도_보내지_않는다() {
        callee.willAnswer(CommandKind.CANCEL, Failed)
        repeat(FAILURES_TO_OPEN) { assertFails(Command.CANCEL, PortFailure(FailureKind.FAILED)) }

        Command.entries.forEach { assertFails(it, PortFailure(FailureKind.NOT_PERMITTED)) }

        assertThat(callee.received).hasSize(FAILURES_TO_OPEN)
        assertThat(breaker.metrics.numberOfNotPermittedCalls).isEqualTo(Command.entries.size.toLong())
    }

    private fun send(command: Command) {
        when (command) {
            Command.RESERVE -> port.batchReserveStock(ITEMS)
            Command.CONFIRM -> port.confirmReservations(RESERVATIONS)
            Command.CANCEL -> port.cancelReservations(RESERVATIONS)
            Command.CANCEL_CONFIRMED -> port.cancelConfirmedReservations(RESERVATIONS)
            Command.INCREASE -> port.increaseStock(100L, 1, "key-1")
        }
    }

    private fun assertFails(command: Command, expected: PortFailure) {
        val thrown = catchThrowable { send(command) }
        assertThat(thrown).`as`("%s 실패", command).isNotNull()
        assertThat(failureReader.read(thrown)).isEqualTo(expected)
    }

    private fun assertSentAndRecorded(times: Int, record: BreakerRecord) {
        assertThat(callee.received).hasSize(times)
        assertThat(breaker.record()).isEqualTo(record)
    }

    private fun assertResentAsIs() {
        assertThat(callee.received).hasSize(2)
        assertThat(callee.received[1].copy(budget = null)).isEqualTo(callee.received[0].copy(budget = null))
        assertThat(callee.received[0].requestKey).isNotBlank()
    }

    private fun assertBudgetsOfFiveSeconds() {
        assertThat(callee.received).isNotEmpty()
        assertThat(callee.received.map { it.budget!! }).allSatisfy { assertThat(it).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(5)) }
    }

    private fun startOver() {
        callee.forgetEverything()
        breaker.reset()
    }

    private fun openBuyerRequest(claimKey: String) {
        IdempotencyRequestContext.open(PendingIdempotency(claimKey, "POST", "/api/v1/orders", "fp", 24L))
    }

    private fun connectBeforeTiming() {
        port.cancelReservations(RESERVATIONS)
        startOver()
    }

    private fun timed(action: () -> Unit): Duration {
        val startedAt = System.nanoTime()
        action()
        return Duration.ofNanos(System.nanoTime() - startedAt)
    }

    companion object {
        private const val WINDOW = 10
        private const val FAILURES_TO_OPEN = 5
        private val ITEMS = listOf(100L to 2)
        private val RESERVATIONS = listOf("rsv-1", "rsv-2")
    }
}
