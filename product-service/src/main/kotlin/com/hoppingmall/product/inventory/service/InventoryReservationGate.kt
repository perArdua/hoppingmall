package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.exception.InventoryBusyException
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Component
class InventoryReservationGate(
    meterRegistry: MeterRegistry,
    @Value("\${inventory.bucket.count:8}") bucketCount: Int,
    @Value("\${inventory.semaphore.permits:0}") permitsOverride: Int,
    @Value("\${inventory.reserve.max-waiting:100}") private val maxWaiting: Int = DEFAULT_MAX_WAITING,
    @Value("\${inventory.reserve.max-waiting-per-product:80}") private val maxWaitingPerProduct: Int = DEFAULT_MAX_WAITING_PER_PRODUCT
) {
    val permits: Int = if (permitsOverride > 0) permitsOverride else bucketCount

    private val lock = ReentrantLock()

    private val lines = HashMap<Long, Line>()

    private var waitingCount = 0

    private var lastTicket = 0L

    private val turnOfThread = ThreadLocal<Turn?>()

    private val inFlightKeys = ConcurrentHashMap<String, InFlightKey>()

    private val queueFullCounter = rejectedCounter(meterRegistry, "queue_full")

    private val waitTimeoutCounter = rejectedCounter(meterRegistry, "wait_timeout")

    init {
        require(maxWaiting > 0) { "inventory.reserve.max-waiting must be positive" }
        require(maxWaitingPerProduct > 0) { "inventory.reserve.max-waiting-per-product must be positive" }
        Gauge.builder("inventory.semaphore.available", this) { gate -> gate.minAvailable().toDouble() }
            .description("Smallest number of free reserve permits across products")
            .register(meterRegistry)
        Gauge.builder("inventory.reserve.queue.waiting", this) { gate -> gate.waiting().toDouble() }
            .description("Reserves waiting in arrival order for a permit")
            .register(meterRegistry)
    }

    fun <T> withPermits(productIds: Collection<Long>, block: () -> T): T {
        if (turnOfThread.get()?.covers(productIds) == true) return block()
        val turn = takeWithoutWaiting(productIds) ?: throw busy()
        try {
            return block()
        } finally {
            leave(turn)
        }
    }

    fun <T> withPermits(productIds: Collection<Long>, requestKey: String, block: () -> T): T {
        enter(requestKey)
        try {
            return withPermits(productIds, block)
        } finally {
            leave(requestKey)
        }
    }

    fun <T> usingTurn(turn: Turn, block: () -> T): T {
        check(turn.answer == Answer.CALLED) { "permits are not held" }
        turnOfThread.set(turn)
        try {
            return block()
        } finally {
            turnOfThread.remove()
        }
    }

    fun lineUp(quantities: Map<Long, Int>): Turn = lock.withLock {
        val turn = Turn(quantities, ++lastTicket)
        if (takePermits(turn)) return turn
        val full = waitingCount >= maxWaiting || quantities.keys.any { lineOf(it).waiting.size >= maxWaitingPerProduct }
        if (full) {
            quantities.keys.forEach(::forgetIfIdle)
            throw busy()
        }
        waitingCount++
        quantities.keys.forEach { lineOf(it).waiting.add(turn) }
        turn
    }

    suspend fun await(turn: Turn, waitMs: Long): Answer? {
        withTimeoutOrNull(waitMs) { turn.answered.await() }
        return lock.withLock {
            if (turn.answer == null && stopWaiting(turn)) waitTimeoutCounter.increment()
            turn.answer
        }
    }

    fun waitingFor(productIds: Collection<Long>): Set<Turn> = lock.withLock {
        productIds.flatMapTo(LinkedHashSet()) { lines[it]?.waiting.orEmpty() }
    }

    fun answerSoldOut(turns: Collection<Turn>) {
        val soldOut = lock.withLock {
            turns.filter { stopWaiting(it) }.onEach { it.answer = Answer.SOLD_OUT }
        }
        soldOut.forEach { it.answered.complete(Unit) }
    }

    fun leave(turn: Turn) {
        val called = lock.withLock {
            if (turn.left) return
            turn.left = true
            stopWaiting(turn)
            if (turn.answer != Answer.CALLED) return
            turn.productIds.forEach { lineOf(it).available++ }
            callWaiting(turn.productIds).also { turn.productIds.forEach(::forgetIfIdle) }
        }
        called.forEach { it.answered.complete(Unit) }
    }

    fun waiting(): Int = lock.withLock { waitingCount }

    fun minAvailable(): Int = lock.withLock { lines.values.minOfOrNull { it.available } ?: permits }

    fun awaitInFlight(requestKey: String, timeoutMs: Long): Boolean {
        val inFlight = inFlightKeys[requestKey] ?: return true
        if (timeoutMs <= 0) return false
        return try {
            inFlight.done.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (e: TimeoutException) {
            false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun takeWithoutWaiting(productIds: Collection<Long>): Turn? = lock.withLock {
        val turn = Turn(productIds.associateWith { 0 }, ++lastTicket)
        if (takePermits(turn)) turn else null
    }

    private fun takePermits(turn: Turn): Boolean {
        if (turn.productIds.any { (lines[it]?.available ?: permits) == 0 }) return false
        turn.productIds.forEach { lineOf(it).available-- }
        turn.answer = Answer.CALLED
        return true
    }

    private fun callWaiting(productIds: Collection<Long>): List<Turn> {
        val called = mutableListOf<Turn>()
        val inArrivalOrder = productIds.flatMapTo(sortedSetOf(compareBy(Turn::ticket))) { lineOf(it).waiting }
        for (turn in inArrivalOrder) {
            if (productIds.none { lineOf(it).available > 0 }) break
            if (!takePermits(turn)) continue
            stopWaiting(turn)
            called += turn
        }
        return called
    }

    private fun stopWaiting(turn: Turn): Boolean {
        val waited = turn.productIds.filter { lines[it]?.waiting?.remove(turn) == true }.isNotEmpty()
        if (waited) {
            waitingCount--
            turn.productIds.forEach(::forgetIfIdle)
        }
        return waited
    }

    private fun lineOf(productId: Long): Line = lines.getOrPut(productId) { Line(permits) }

    private fun forgetIfIdle(productId: Long) {
        val line = lines[productId] ?: return
        if (line.available == permits && line.waiting.isEmpty()) lines.remove(productId)
    }

    private fun rejectedCounter(meterRegistry: MeterRegistry, reason: String): Counter =
        Counter.builder("inventory.reserve.rejected").tag("reason", reason).register(meterRegistry)

    private fun busy(): InventoryBusyException {
        queueFullCounter.increment()
        return InventoryBusyException()
    }

    private fun enter(requestKey: String) {
        inFlightKeys.compute(requestKey) { _, current -> (current ?: InFlightKey()).also { it.holders++ } }
    }

    private fun leave(requestKey: String) {
        inFlightKeys.computeIfPresent(requestKey) { _, current ->
            current.holders--
            if (current.holders > 0) {
                current
            } else {
                current.done.complete(Unit)
                null
            }
        }
    }

    enum class Answer { CALLED, SOLD_OUT }

    class Turn internal constructor(private val quantities: Map<Long, Int>, internal val ticket: Long) {
        internal val answered = CompletableDeferred<Unit>()

        @Volatile
        internal var answer: Answer? = null

        internal var left = false

        val productIds: Set<Long> get() = quantities.keys

        val isCalled: Boolean get() = answer == Answer.CALLED

        fun needsMoreThan(stocks: Map<Long, Long>): Boolean =
            quantities.any { (productId, quantity) -> stocks[productId]?.let { it < quantity } ?: false }

        internal fun covers(productIds: Collection<Long>): Boolean = this.productIds.containsAll(productIds)
    }

    private class Line(var available: Int) {
        val waiting = LinkedHashSet<Turn>()
    }

    private class InFlightKey {
        var holders = 0
        val done = CompletableFuture<Unit>()
    }

    private companion object {
        const val DEFAULT_MAX_WAITING = 100
        const val DEFAULT_MAX_WAITING_PER_PRODUCT = 80
    }
}
