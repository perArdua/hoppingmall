package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.service.InventoryReservationGate.Answer
import com.hoppingmall.product.inventory.service.InventoryReservationGate.Turn
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

@DisplayName("재고 예약의 도착 순서 줄")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InventoryReservationTurnTest {

    private val meterRegistry = SimpleMeterRegistry()

    @Test
    fun 허가가_비면_먼저_온_예약부터_한_건씩_차례가_온다() {
        val gate = gate(permits = 1)
        val turns = List(4) { gate.lineUp(A) }

        turns.indices.forEach { current ->
            assertThat(turns.map { it.isCalled }).isEqualTo(turns.indices.map { it <= current })
            gate.leave(turns[current])
        }

        assertIdle(gate, permits = 1)
    }

    @Test
    fun 줄이_있으면_기다리지_않는_예약이_새치기하지_못한다() {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A)
        val waiting = gate.lineUp(A)

        gate.leave(holder)

        assertThat(waiting.isCalled).isTrue()
        assertThatThrownBy { gate.withPermits(A.keys) { } }.isInstanceOf(InventoryBusyException::class.java)
        gate.leave(waiting)
        assertThat(gate.withPermits(A.keys) { "done" }).isEqualTo("done")
    }

    @Test
    fun 두_상품을_기다리는_예약은_한_상품의_허가만_쥐고_기다리지_않는다() {
        val gate = gate(permits = 1)
        val holderOfB = gate.lineUp(B)
        val both = gate.lineUp(A + B)

        val onlyA = gate.lineUp(A)
        assertThat(onlyA.isCalled).isTrue()

        gate.leave(holderOfB)
        assertThat(both.isCalled).isFalse()
        gate.leave(onlyA)
        assertThat(both.isCalled).isTrue()
        gate.leave(both)
        assertIdle(gate, permits = 1)
    }

    @Test
    fun 두_상품의_허가가_함께_비면_상품이_달라도_먼저_온_예약이_먼저다() {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A + B)
        val firstForB = gate.lineUp(B)
        val both = gate.lineUp(A + B)
        val lastForA = gate.lineUp(A)

        gate.leave(holder)

        assertThat(listOf(firstForB, both, lastForA).map { it.isCalled }).containsExactly(true, false, true)
        gate.leave(firstForB)
        gate.leave(lastForA)
        assertThat(both.isCalled).isTrue()
    }

    @Test
    fun 상품_하나의_줄이_상한이면_그_상품만_거절하고_다른_상품은_줄을_설_수_있다() {
        val gate = gate(permits = 1, maxWaiting = 10, maxWaitingPerProduct = 2)
        repeat(3) { gate.lineUp(A) }

        assertThatThrownBy { gate.lineUp(A) }.isInstanceOf(InventoryBusyException::class.java)
        assertThatThrownBy { gate.lineUp(A + B) }.isInstanceOf(InventoryBusyException::class.java)

        assertThat(gate.lineUp(B).isCalled).isTrue()
        assertThat(gate.lineUp(B).isCalled).isFalse()
        assertThat(rejected("queue_full")).isEqualTo(2.0)
        assertThat(gate.waiting()).isEqualTo(3)
        assertThat(meterRegistry.get("inventory.reserve.queue.waiting").gauge().value()).isEqualTo(3.0)
    }

    @Test
    fun 전체_줄이_상한이면_허가가_남은_상품만_바로_차례가_온다() {
        val gate = gate(permits = 1, maxWaiting = 2, maxWaitingPerProduct = 2)
        repeat(3) { gate.lineUp(A) }
        gate.lineUp(B)

        assertThatThrownBy { gate.lineUp(B) }.isInstanceOf(InventoryBusyException::class.java)
        assertThat(gate.lineUp(C).isCalled).isTrue()
    }

    @Test
    fun 줄을_떠난_자리는_다시_쓸_수_있다() {
        val gate = gate(permits = 1, maxWaiting = 1, maxWaitingPerProduct = 1)
        val holder = gate.lineUp(A)
        repeat(3) { gate.leave(gate.lineUp(A)) }

        val waiting = gate.lineUp(A)
        gate.leave(holder)

        assertThat(waiting.isCalled).isTrue()
        gate.leave(waiting)
        gate.leave(waiting)
        assertIdle(gate, permits = 1)
    }

    @Test
    fun 기다리는_시간을_넘기면_줄에서_빠지고_뒤에_빈_허가를_가져가지_않는다() = runBlocking<Unit> {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A)
        val timedOut = gate.lineUp(A)

        assertThat(gate.await(timedOut, 30)).isNull()

        assertThat(gate.waiting()).isZero()
        assertThat(rejected("wait_timeout")).isEqualTo(1.0)
        gate.leave(holder)
        assertThat(timedOut.isCalled).isFalse()
        assertIdle(gate, permits = 1)
    }

    @Test
    fun 남은_시간이_없으면_기다리지_않는다() = runBlocking<Unit> {
        val gate = gate(permits = 1)
        gate.lineUp(A)

        assertThat(gate.await(gate.lineUp(A), -5)).isNull()
        assertThat(gate.waiting()).isZero()
    }

    @Test
    fun 차례가_이미_왔으면_남은_시간이_없어도_차례를_쓴다() = runBlocking<Unit> {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A)
        val waiting = gate.lineUp(A)
        gate.leave(holder)

        assertThat(gate.await(waiting, 0)).isEqualTo(Answer.CALLED)
        assertThat(rejected("wait_timeout")).isZero()
    }

    @Test
    fun 기다리다_취소된_예약은_떠나면서_줄과_허가를_남기지_않는다() = runBlocking<Unit> {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A)
        val cancelled = gate.lineUp(A)
        val next = gate.lineUp(A)
        val waiting = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            try {
                gate.await(cancelled, 30_000)
            } finally {
                gate.leave(cancelled)
            }
        }

        waiting.cancelAndJoin()
        gate.leave(holder)

        assertThat(next.isCalled).isTrue()
        gate.leave(next)
        assertIdle(gate, permits = 1)
    }

    @Test
    fun 재고_부족을_들은_예약은_줄에서_빠지고_차례가_온_예약에는_들리지_않는다() = runBlocking<Unit> {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A)
        val called = gate.lineUp(A)
        val soldOut = gate.lineUp(A)
        val stays = gate.lineUp(A)
        assertThat(gate.waitingFor(A.keys)).containsExactly(called, soldOut, stays)
        gate.leave(holder)

        gate.answerSoldOut(listOf(called, soldOut))

        assertThat(gate.await(called, 0)).isEqualTo(Answer.CALLED)
        assertThat(gate.await(soldOut, 0)).isEqualTo(Answer.SOLD_OUT)
        assertThat(gate.waitingFor(A.keys)).containsExactly(stays)
        gate.leave(soldOut)
        gate.leave(called)
        assertThat(stays.isCalled).isTrue()
        gate.leave(stays)
        assertIdle(gate, permits = 1)
    }

    @Test
    fun 한_상품이라도_수량보다_적게_남았을_때만_모자란_것이고_재고를_모르는_상품은_모자라다고_하지_않는다() {
        val turn = gate(permits = 1).lineUp(mapOf(1L to 2, 2L to 3))

        assertThat(turn.needsMoreThan(mapOf(1L to 2L, 2L to 3L))).isFalse()
        assertThat(turn.needsMoreThan(mapOf(1L to 2L, 2L to 2L))).isTrue()
        assertThat(turn.needsMoreThan(mapOf(1L to 2L))).isFalse()
        assertThat(turn.needsMoreThan(mapOf(3L to 0L))).isFalse()
    }

    @Test
    fun 차례가_온_예약은_같은_스레드에서_허가를_또_얻지_않고_차례가_없으면_쓸_수_없다() {
        val gate = gate(permits = 1)
        val holder = gate.lineUp(A)
        val waiting = gate.lineUp(A)

        assertThat(gate.usingTurn(holder) { gate.withPermits(A.keys, "key-1") { gate.awaitInFlight("key-1", 0) } }).isFalse()
        assertThatThrownBy { gate.withPermits(A.keys) { } }.isInstanceOf(InventoryBusyException::class.java)
        assertThatThrownBy { gate.usingTurn(waiting) { } }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun 다른_상품은_차례에_들어_있지_않으므로_따로_허가를_얻는다() {
        val gate = gate(permits = 1)
        gate.lineUp(B)

        gate.usingTurn(gate.lineUp(A)) {
            assertThatThrownBy { gate.withPermits(B.keys) { } }.isInstanceOf(InventoryBusyException::class.java)
        }
    }

    @ParameterizedTest
    @CsvSource("0,1", "-1,1", "1,0", "1,-1")
    fun 줄의_상한이_1보다_작으면_생성할_수_없다(maxWaiting: Int, maxWaitingPerProduct: Int) {
        assertThatThrownBy { gate(permits = 1, maxWaiting = maxWaiting, maxWaitingPerProduct = maxWaitingPerProduct) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("inventory.reserve.max-waiting")
    }

    @Test
    fun 설정이_없으면_상품마다_80건_전체_100건까지_기다린다() {
        val gate = InventoryReservationGate(meterRegistry, 8, 0)

        assertThat(waitingUntilFull(gate, A)).isEqualTo(80)
        assertThat(waitingUntilFull(gate, B)).isEqualTo(20)
    }

    private fun waitingUntilFull(gate: InventoryReservationGate, quantities: Map<Long, Int>): Int {
        val before = gate.waiting()
        while (runCatching { gate.lineUp(quantities) }.isSuccess) Unit
        return gate.waiting() - before
    }

    private fun assertIdle(gate: InventoryReservationGate, permits: Int) {
        assertThat(gate.waiting()).isZero()
        assertThat(gate.minAvailable()).isEqualTo(permits)
        val again: List<Turn> = List(permits) { gate.lineUp(A + B) }
        assertThat(again).allMatch { it.isCalled }
        assertThat(gate.lineUp(A + B).isCalled).isFalse()
    }

    private fun rejected(reason: String) = meterRegistry.counter("inventory.reserve.rejected", "reason", reason).count()

    private fun gate(permits: Int, maxWaiting: Int = 100, maxWaitingPerProduct: Int = 80) =
        InventoryReservationGate(meterRegistry, permits, 0, maxWaiting, maxWaitingPerProduct)

    private companion object {
        val A = mapOf(1L to 1)
        val B = mapOf(2L to 1)
        val C = mapOf(3L to 1)
    }
}
