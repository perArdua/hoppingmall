package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.service.InventoryReservationGate.Answer
import com.hoppingmall.product.inventory.service.InventoryReservationGate.Turn
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class InventoryReservationQueue(
    private val reservationGate: InventoryReservationGate,
    private val requestKeyReservation: InventoryRequestKeyReservation,
    private val meterRegistry: MeterRegistry,
    @Value("\${inventory.reserve.wait-ms:2000}") private val waitMs: Long = DEFAULT_WAIT_MS
) {

    init {
        require(waitMs > 0) { "inventory.reserve.wait-ms must be positive" }
    }

    suspend fun inTurn(
        items: List<Pair<Long, Int>>,
        requestKey: String,
        deadlineMs: Long?,
        reserve: () -> Map<Long, String>
    ): Map<Long, String> {
        if (!waitable(items, requestKey)) return ReserveDeadline.within(deadlineMs, reserve)
        val turn = try {
            reservationGate.lineUp(items.toMap())
        } catch (e: InventoryBusyException) {
            return ReserveDeadline.within(deadlineMs) { requestKeyReservation.answerAfterBusy(requestKey, items, e) }
        }
        try {
            if (!turn.isCalled) {
                val answered = ReserveDeadline.within(deadlineMs) { requestKeyReservation.answerWithoutPermit(requestKey, items) }
                if (answered != null) return answered
            }
            return when (awaitTurn(turn, deadlineMs)) {
                Answer.CALLED -> ReserveDeadline.within(deadlineMs) { reservationGate.usingTurn(turn, reserve) }
                Answer.SOLD_OUT -> ReserveDeadline.within(deadlineMs) {
                    requestKeyReservation.replayOrThrow(requestKey, items, InventoryInsufficientStockException())
                }
                null -> ReserveDeadline.within(deadlineMs) {
                    requestKeyReservation.answerAfterBusy(requestKey, items, InventoryBusyException())
                }
            }
        } finally {
            reservationGate.leave(turn)
        }
    }

    private suspend fun awaitTurn(turn: Turn, deadlineMs: Long?): Answer? {
        if (turn.isCalled) return Answer.CALLED
        val startedAt = System.nanoTime()
        val answer = reservationGate.await(turn, waitLimitMs(deadlineMs))
        waitTimer(answer).record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS)
        return answer
    }

    private fun waitLimitMs(deadlineMs: Long?, now: Long = System.currentTimeMillis()): Long =
        if (deadlineMs == null) waitMs else minOf(waitMs, deadlineMs - ReserveDeadline.MARGIN_MS - now)

    private fun waitable(items: List<Pair<Long, Int>>, requestKey: String): Boolean =
        requestKey.isNotBlank() && requestKey.length <= InventoryReservation.REQUEST_KEY_MAX_LENGTH &&
            items.all { (_, quantity) -> quantity > 0 } && items.distinctBy { it.first }.size == items.size

    private fun waitTimer(answer: Answer?): Timer = Timer.builder("inventory.reserve.queue.wait")
        .description("Time a reserve waited in arrival order for a permit")
        .tag("outcome", answer?.name?.lowercase() ?: "timeout")
        .publishPercentileHistogram()
        .register(meterRegistry)

    private companion object {
        const val DEFAULT_WAIT_MS = 2_000L
    }
}
