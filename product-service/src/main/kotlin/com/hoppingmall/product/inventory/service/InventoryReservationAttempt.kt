package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime

@Component
class InventoryReservationAttempt(
    private val inventoryReservationRepository: InventoryReservationRepository,
    private val keyedReservationInserter: KeyedReservationInserter,
    private val bucketStockService: BucketStockService,
    private val inventoryCacheEvictor: InventoryCacheEvictor,
    private val asyncCacheEvictor: InventoryCacheAsyncEvictor,
    transactionManager: PlatformTransactionManager
) {

    private val reserveTransaction = TransactionTemplate(transactionManager)

    @Value("\${inventory.reservation.ttl-seconds:600}")
    private var ttlSeconds: Long = 600

    fun batchReserveInTransaction(
        items: List<Pair<Long, Int>>,
        lockAll: Boolean,
        requestKey: String? = null
    ): Map<Long, String> {
        val sorted = items.sortedBy { it.first }
        val reservationMap = mutableMapOf<Long, String>()
        sorted.forEach { (productId, quantity) ->
            val reservationId = reserveOne(productId, quantity, lockAll, requestKey)
            reservationMap[productId] = reservationId
        }
        ReserveDeadline.check()
        inventoryCacheEvictor.evictInventoryCacheAfterCommit(reservationMap.keys, asyncCacheEvictor)
        return reservationMap
    }

    fun <T : Any> inReserveTransaction(block: (Boolean) -> T): T {
        try {
            return reserveTransaction.execute { block(false) }!!
        } catch (e: BucketWalkExhaustedException) {
            bucketStockService.recordRestart()
            return reserveTransaction.execute { block(true) }!!
        }
    }

    fun reserveOne(productId: Long, quantity: Int, lockAll: Boolean, requestKey: String? = null): String {
        val deadline = ReserveDeadline.current()
        val reservation = if (deadline != null) {
            InventoryReservation.create(
                productId, quantity,
                LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(deadline + ReserveDeadline.EXPIRY_GRACE_MS), java.time.ZoneId.systemDefault()),
                requestKey = requestKey
            )
        } else {
            InventoryReservation.create(productId, quantity, ttlSeconds, requestKey)
        }
        if (lockAll) {
            bucketStockService.reserveLockingAll(productId, quantity)
        } else {
            bucketStockService.reserve(productId, quantity, reservation.reservationId)
        }

        if (requestKey != null) {
            keyedReservationInserter.insert(reservation)
        } else {
            inventoryReservationRepository.save(reservation)
        }
        return reservation.reservationId
    }
}
