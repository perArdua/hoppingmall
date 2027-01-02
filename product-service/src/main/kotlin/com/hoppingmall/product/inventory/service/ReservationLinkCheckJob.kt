package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.ExpiredReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.data.domain.Limit
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicLong

@Service
@Profile("!test")
class ReservationLinkCheckJob(
    private val inventoryReservationRepository: InventoryReservationRepository,
    private val bucketStockService: BucketStockService,
    private val linkPort: ReservationLinkPort,
    transactionManager: PlatformTransactionManager,
    meterRegistry: MeterRegistry,
    @Value("\${inventory.link-check.batch-size:500}") private val batchSize: Int,
    @Value("\${inventory.link-check.budget-ms:2500}") private val budgetMs: Long,
    @Value("\${inventory.link-check.claim-hours:24}") private val claimHours: Long
) {
    private val logger = LoggerFactory.getLogger(ReservationLinkCheckJob::class.java)
    private val transactionTemplate = TransactionTemplate(transactionManager)

    private val checked = Counter.builder("inventory.linkcheck.checked").register(meterRegistry)
    private val linkedCounter = Counter.builder("inventory.linkcheck.linked").register(meterRegistry)
    private val abortedCounter = Counter.builder("inventory.linkcheck.aborted").register(meterRegistry)
    private val floorCounter = Counter.builder("inventory.linkcheck.floor_expired").register(meterRegistry)
    private val claimedFloorCounter = Counter.builder("inventory.linkcheck.claimed_floor_expired").register(meterRegistry)
    private val failedCycles = Counter.builder("inventory.linkcheck.failed_cycles").register(meterRegistry)
    private val failedProducts = Counter.builder("inventory.linkcheck.failed_products").register(meterRegistry)
    private val cycles = Counter.builder("inventory.linkcheck.cycles").register(meterRegistry)
    private val oldestAgeMs = AtomicLong(0)
    private val linkBatches = LinkCheckBatches(batchSize)

    @Autowired
    private var inventoryCacheEvictor: InventoryCacheEvictor? = null

    init {
        require(claimHours > ORDER_ENDS_WITHIN_HOURS) {
            "inventory.link-check.claim-hours must be longer than the $ORDER_ENDS_WITHIN_HOURS hours order-service may keep a paid order open: $claimHours"
        }
        Gauge.builder("inventory.linkcheck.queue_oldest_age_seconds", oldestAgeMs) { it.get() / 1000.0 }
            .description("now - oldest expires_at among RESERVED rows past expiry")
            .register(meterRegistry)
    }

    @Scheduled(fixedDelayString = "\${inventory.link-check.interval-ms:3000}")
    fun run() {
        runCycle(LocalDateTime.now())
    }

    fun runCycle(now: LocalDateTime): CycleResult {
        cycles.increment()
        val started = System.currentTimeMillis()
        updateOldestAge(now)
        expireClaimedFloor(now)
        var linkedTotal = 0
        var abortedTotal = 0
        var batches = 0
        var failed = false
        var onLastPass = linkBatches.resumeAfter == null
        var waiting = emptyList<ExpiredReservation>()
        var endReached = false
        val unansweredIds = mutableSetOf<String>()
        val failedProductIds = mutableSetOf<Long>()
        while (System.currentTimeMillis() - started < budgetMs) {
            if (waiting.isEmpty()) {
                if (endReached) {
                    linkBatches.restart()
                    if (onLastPass) break
                    onLastPass = true
                }
                waiting = collectCandidates(now, failedProductIds, linkBatches.resumeAfter)
                endReached = waiting.size < batchSize
                if (waiting.isEmpty()) continue
            }
            val asked = linkBatches.nextOf(waiting)
            batches++
            val result = try {
                linkPort.check(asked.map { it.reservationId })
            } catch (e: Exception) {
                failedCycles.increment()
                failed = true
                linkBatches.failed(asked)
                logger.warn("연결 확인 실패, 물어본 예약은 그대로 두고 다음 주기에 그 뒤부터 물음: n={}, error={}", asked.size, e.toString())
                break
            }
            linkBatches.answered(asked)
            checked.increment(asked.size.toDouble())
            linkedTotal += claim(result.linked, now)
            abortedTotal += abort(asked, result.aborted, failedProductIds)
            unansweredIds += asked.map { it.reservationId } - result.linked.toSet() - result.aborted.toSet()
            waiting = waiting.drop(asked.size).filterNot { it.productId in failedProductIds }
        }
        if (unansweredIds.isNotEmpty()) logger.warn("연결 확인 답에 빠진 예약은 그대로 둠: n={}", unansweredIds.size)
        val floor = expireFloor(now)
        return CycleResult(batches, linkedTotal, abortedTotal, floor, failed)
    }

    private fun updateOldestAge(now: LocalDateTime) {
        val oldest = inventoryReservationRepository.oldestExpiredExpiresAt(now)
        oldestAgeMs.set(if (oldest == null) 0 else Duration.between(oldest, now).toMillis())
    }

    private fun collectCandidates(
        now: LocalDateTime,
        excludedProductIds: Set<Long>,
        resumeAfter: ExpiredReservation?
    ): List<ExpiredReservation> {
        val out = mutableListOf<ExpiredReservation>()
        val products = inventoryReservationRepository.countExpiredGroupByProduct(now)
            .map { (it[0] as Number).toLong() }
            .filterNot { it in excludedProductIds }
            .filter { resumeAfter == null || it >= resumeAfter.productId }
            .sorted()
        for (productId in products) {
            val remaining = batchSize - out.size
            if (remaining <= 0) break
            val after = resumeAfter?.takeIf { it.productId == productId }
            out += inventoryReservationRepository.findExpiredAfter(
                productId, now, after?.expiresAt ?: BEFORE_ALL, after?.id ?: 0, Limit.of(remaining)
            )
        }
        return out
    }

    private fun claim(linked: List<String>, now: LocalDateTime): Int {
        if (linked.isEmpty()) return 0
        val n = transactionTemplate.execute {
            val reserved = lockWithStatus(linked, RESERVED)
            if (reserved.isEmpty()) return@execute 0
            inventoryReservationRepository.claimLockedByIds(
                reserved.map { it.id }, LocalDateTime.now().plusHours(claimHours), LocalDateTime.now()
            )
        } ?: 0
        linkedCounter.increment(n.toDouble())
        return n
    }

    private fun abort(candidates: List<ExpiredReservation>, aborted: List<String>, failedProductIds: MutableSet<Long>): Int {
        if (aborted.isEmpty()) return 0
        val abortedSet = aborted.toSet()
        val total = expireByProduct(
            candidates.filter { it.reservationId in abortedSet }.groupBy({ it.productId }, { it.reservationId }),
            failedProductIds
        )
        abortedCounter.increment(total.toDouble())
        return total
    }

    private fun expireFloor(now: LocalDateTime): Int {
        val rows = inventoryReservationRepository.findReservedCreatedBefore(now.minusHours(claimHours), batchSize)
        if (rows.isEmpty()) return 0
        val total = expireByProduct(rows.groupBy({ (it[1] as Number).toLong() }, { it[0] as String }))
        floorCounter.increment(total.toDouble())
        if (total > 0) logger.warn("{}시간 동안 연결 여부를 확인하지 못한 예약 만료: n={}", claimHours, total)
        return total
    }

    private fun expireClaimedFloor(now: LocalDateTime) {
        val rows = inventoryReservationRepository.findClaimedExpiredBefore(now, batchSize)
        if (rows.isEmpty()) return
        val total = expireByProduct(
            rows.groupBy({ (it[1] as Number).toLong() }, { it[0] as String }),
            expire = ::expireClaimedLocked
        )
        claimedFloorCounter.increment(total.toDouble())
        if (total > 0) logger.warn("선점 기한이 지난 CLAIMED 예약 만료: n={}", total)
    }

    private fun expireByProduct(
        reservationIdsByProduct: Map<Long, List<String>>,
        failedProductIds: MutableSet<Long> = mutableSetOf(),
        expire: (Long, List<String>) -> Int = ::expireLocked
    ): Int {
        var total = 0
        reservationIdsByProduct.toSortedMap().forEach { (productId, reservationIds) ->
            try {
                total += expire(productId, reservationIds)
            } catch (e: Exception) {
                failedProductIds.add(productId)
                failedProducts.increment()
                logger.error("링크 확인 만료 처리 실패: productId={}", productId, e)
            }
        }
        return total
    }

    private fun expireLocked(productId: Long, reservationIds: List<String>): Int =
        expireWithStatus(productId, reservationIds, RESERVED)

    private fun expireClaimedLocked(productId: Long, reservationIds: List<String>): Int =
        expireWithStatus(productId, reservationIds, CLAIMED)

    private fun expireWithStatus(productId: Long, reservationIds: List<String>, status: String): Int =
        transactionTemplate.execute {
            val locked = lockWithStatus(reservationIds, status)
            if (locked.isEmpty()) return@execute 0
            inventoryReservationRepository.expireLockedByIds(locked.map { it.id }, LocalDateTime.now())
            bucketStockService.restore(productId, locked.sumOf { it.quantity })
            inventoryCacheEvictor?.evictAfterCommit(productId)
            locked.size
        } ?: 0

    private fun lockWithStatus(reservationIds: List<String>, status: String): List<LockedReservation> {
        val ids = inventoryReservationRepository.findIdsByReservationIdIn(reservationIds)
        if (ids.isEmpty()) return emptyList()
        return inventoryReservationRepository.lockByIds(ids)
            .filter { it[2].toString() == status }
            .map { LockedReservation((it[0] as Number).toLong(), (it[1] as Number).toInt()) }
    }

    private data class LockedReservation(val id: Long, val quantity: Int)

    data class CycleResult(val batches: Int, val linked: Int, val aborted: Int, val floor: Int, val failed: Boolean)

    companion object {
        private const val RESERVED = "RESERVED"
        private const val CLAIMED = "CLAIMED"
        private const val ORDER_ENDS_WITHIN_HOURS = 23L
        private val BEFORE_ALL: LocalDateTime = LocalDateTime.of(1970, 1, 1, 0, 0)
    }
}
