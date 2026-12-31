package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime

@Component
class InventoryRequestKeyReservation(
    private val inventoryReservationRepository: InventoryReservationRepository,
    private val reservationGate: InventoryReservationGate,
    private val reservationAttempt: InventoryReservationAttempt,
    private val bucketStockService: BucketStockService,
    meterRegistry: MeterRegistry,
    transactionManager: PlatformTransactionManager
) {

    private val log = LoggerFactory.getLogger(InventoryCommandServiceImpl::class.java)

    private val reserveTransaction = TransactionTemplate(transactionManager)

    private val keyConflictReplayCounter = Counter.builder("inventory.reserve.replayed")
        .tag("reason", "key_conflict")
        .description("Reserves that lost a request key conflict and returned the committed reservations")
        .register(meterRegistry)

    private val busyReplayCounter = Counter.builder("inventory.reserve.replayed")
        .tag("reason", "busy")
        .description("Reserves refused a permit that returned the same request key's in-progress reservations")
        .register(meterRegistry)

    private val busySoldOutCounter = Counter.builder("inventory.reserve.sold_out")
        .tag("reason", "busy")
        .description("Reserves refused a permit that were answered insufficient stock from the committed bucket totals")
        .register(meterRegistry)

    private val deadlockRetryCounter = Counter.builder("inventory.reserve.retried")
        .tag("reason", "deadlock")
        .description("Request key reserves rolled back by an InnoDB deadlock and run again")
        .register(meterRegistry)

    @Value("\${inventory.semaphore.same-key-wait-ms:2000}")
    private var sameKeyWaitMs: Long = 2000

    fun reserve(items: List<Pair<Long, Int>>, requestKey: String): Map<Long, String> {
        return try {
            withReserveGate(items.map { it.first }, requestKey) {
                try {
                    retryingDeadlock(requestKey) { reservationAttempt.inReserveTransaction { lockAll -> replayOrReserve(requestKey, items, lockAll) } }
                } catch (e: DataIntegrityViolationException) {
                    replayAfterViolation(requestKey, items, e)
                } catch (e: InventoryInsufficientStockException) {
                    answerWaitingSoldOut(items)
                    replayOrThrow(requestKey, items, e)
                }
            }
        } catch (e: InventoryBusyException) {
            answerAfterBusy(requestKey, items, e)
        }
    }

    fun replayOrThrow(requestKey: String, items: List<Pair<Long, Int>>, soldOut: InventoryInsufficientStockException): Map<Long, String> =
        reserveTransaction.execute {
            replayInProgress(inventoryReservationRepository.findByRequestKey(requestKey), requestKey, items, "재고 부족")
        } ?: throw soldOut

    private fun answerWaitingSoldOut(items: List<Pair<Long, Int>>) {
        val waiting = reservationGate.waitingFor(items.map { it.first })
        if (waiting.isEmpty()) return
        runCatching { bucketStockService.committedStocks(waiting.flatMap { it.productIds }) }
            .onSuccess { stocks -> reservationGate.answerSoldOut(waiting.filter { it.needsMoreThan(stocks) }) }
            .onFailure { log.warn("기다리는 예약에 재고 부족을 알리지 못함: productIds={}", items.map { it.first }, it) }
    }

    fun answerAfterBusy(requestKey: String, items: List<Pair<Long, Int>>, busy: InventoryBusyException): Map<Long, String> {
        reservationGate.awaitInFlight(requestKey, busyReplayWaitMs())
        return answerWithoutPermit(requestKey, items) ?: throw busy
    }

    fun answerWithoutPermit(requestKey: String, items: List<Pair<Long, Int>>): Map<Long, String>? {
        var soldOut = false
        val replayed = reserveTransaction.execute {
            val stockShort = bucketStockService.isSoldOut(items)
            val existing = inventoryReservationRepository.findByRequestKey(requestKey)
            soldOut = stockShort && existing.all { it.status in CLOSED }
            replayInProgress(existing, requestKey, items, "허가 초과")
        }
        if (replayed != null) {
            busyReplayCounter.increment()
            return replayed
        }
        if (!soldOut) return null
        busySoldOutCounter.increment()
        throw InventoryInsufficientStockException()
    }

    private fun busyReplayWaitMs(now: Long = System.currentTimeMillis()): Long {
        val deadline = ReserveDeadline.current() ?: return sameKeyWaitMs
        return minOf(sameKeyWaitMs, deadline - ReserveDeadline.MARGIN_MS - now)
    }

    private fun <T> retryingDeadlock(requestKey: String, block: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: PessimisticLockingFailureException) {
                if (!KeyedReservationInserter.isDeadlock(e) || attempt >= DEADLOCK_ATTEMPTS) throw e
                deadlockRetryCounter.increment()
                log.info("요청 키 예약이 교착으로 롤백되어 다시 함: requestKey={}, attempt={}", requestKey, attempt)
                ReserveDeadline.check()
                attempt++
            }
        }
    }

    private fun replayOrReserve(requestKey: String, items: List<Pair<Long, Int>>, lockAll: Boolean): Map<Long, String> {
        val existing = inventoryReservationRepository.findByRequestKey(requestKey)
        if (existing.isEmpty()) return reservationAttempt.batchReserveInTransaction(items, lockAll, requestKey)
        if (existing.all { it.status in CLOSED }) {
            inventoryReservationRepository.releaseRequestKey(existing.mapNotNull { it.id }, requestKey, LocalDateTime.now())
            return reservationAttempt.batchReserveInTransaction(items, lockAll, requestKey)
        }
        return replay(existing, items)
    }

    private fun replayAfterViolation(
        requestKey: String,
        items: List<Pair<Long, Int>>,
        violation: DataIntegrityViolationException
    ): Map<Long, String> {
        val keyConflict = KeyedReservationInserter.isRequestKeyConflict(violation)
        val replayed = try {
            reserveTransaction.execute { findReplayable(requestKey, items) } ?: throw violation
        } catch (e: Exception) {
            if (keyConflict) log.error("요청 키 충돌이 재생으로 끝나지 않음: {}", violation.mostSpecificCause.message)
            throw e
        }
        if (keyConflict) {
            keyConflictReplayCounter.increment()
            log.info("요청 키 충돌 뒤 먼저 커밋된 예약을 돌려줌: requestKey={}, count={}", requestKey, replayed.size)
        }
        return replayed
    }

    private fun findReplayable(requestKey: String, items: List<Pair<Long, Int>>): Map<Long, String>? {
        val existing = inventoryReservationRepository.findByRequestKey(requestKey)
        if (existing.isEmpty()) return null
        return replay(existing, items)
    }

    private fun replayInProgress(
        existing: List<InventoryReservation>,
        requestKey: String,
        items: List<Pair<Long, Int>>,
        reason: String
    ): Map<Long, String>? {
        if (existing.isEmpty() || existing.any { it.status !in REPLAYABLE }) return null
        val replayed = replay(existing, items)
        log.info("{} 뒤 같은 요청 키의 진행 중 예약을 돌려줌: requestKey={}, count={}", reason, requestKey, replayed.size)
        return replayed
    }

    private fun replay(existing: List<InventoryReservation>, items: List<Pair<Long, Int>>): Map<Long, String> {
        val requested = items.toMap()
        val sameRequest = existing.size == items.size && existing.all { requested[it.productId] == it.quantity }
        if (!sameRequest || existing.any { it.status !in REPLAYABLE }) throw ReservationRequestKeyConflictException()
        return existing.associate { it.productId to it.reservationId }
    }

    private fun <T> withReserveGate(productIds: List<Long>, requestKey: String, block: () -> T): T =
        reservationGate.withPermits(productIds, requestKey, block)

    companion object {
        private val REPLAYABLE = setOf(ReservationStatus.RESERVED, ReservationStatus.CLAIMED)
        private val CLOSED = setOf(ReservationStatus.CONFIRMED, ReservationStatus.CANCELLED, ReservationStatus.EXPIRED)
        private const val DEADLOCK_ATTEMPTS = 3
    }
}
