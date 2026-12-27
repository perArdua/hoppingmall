package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.dto.request.InventoryAdjustRequest
import com.hoppingmall.product.inventory.dto.request.InventoryInitRequest
import com.hoppingmall.product.inventory.dto.request.InventoryUpdateRequest
import com.hoppingmall.product.inventory.dto.response.InventoryResponse
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.inventory.exception.InvalidReservationRequestKeyException
import com.hoppingmall.product.inventory.exception.InventoryAlreadyExistsException
import com.hoppingmall.product.inventory.exception.InventoryInvalidQuantityException
import com.hoppingmall.product.inventory.exception.InventoryInvalidStockAdjustmentException
import com.hoppingmall.product.inventory.exception.InventoryInvalidStockChangeQuantityException
import com.hoppingmall.product.inventory.exception.InventoryNotFoundException
import com.hoppingmall.product.inventory.exception.InventoryStockChangedException
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.product.exception.ProductNotFoundException
import org.springframework.cache.annotation.CacheEvict
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime

@Service
@Transactional
class InventoryCommandServiceImpl(
    private val inventoryRepository: InventoryRepository,
    private val inventoryReservationRepository: InventoryReservationRepository,
    private val productRepository: ProductRepository,
    private val bucketStockService: BucketStockService,
    private val reservationGate: InventoryReservationGate,
    private val inventoryCacheEvictor: InventoryCacheEvictor,
    private val reservationAttempt: InventoryReservationAttempt,
    private val requestKeyReservation: InventoryRequestKeyReservation,
    private val cancelGate: InventoryCancelGate,
    transactionManager: PlatformTransactionManager
) : InventoryCommandService {

    private val cancelTransaction = TransactionTemplate(transactionManager)

    override fun initStock(request: InventoryInitRequest): InventoryResponse {
        val productId = requireNotNull(request.productId)
        val stockQuantity = requireNotNull(request.stockQuantity)
        if (!productRepository.existsById(productId)) {
            throw ProductNotFoundException()
        }

        if (inventoryRepository.existsByProductId(productId)) {
            throw InventoryAlreadyExistsException()
        }

        val inventory = Inventory.create(
            productId = productId,
            stockQuantity = stockQuantity
        )
        val savedInventory = inventoryRepository.save(inventory)
        bucketStockService.initBuckets(productId, stockQuantity)
        return InventoryResponse.from(savedInventory)
    }

    @CacheEvict(cacheNames = ["inventory"], key = "#productId")
    override fun updateStock(productId: Long, request: InventoryUpdateRequest): InventoryResponse {
        val inventory = inventoryRepository.findByProductIdForUpdate(productId)
            ?.takeIf { it.deletedAt == null }
            ?: throw InventoryNotFoundException()

        val stockQuantity = requireNotNull(request.stockQuantity)
        val expectedStockQuantity = requireNotNull(request.expectedStockQuantity)
        if (!bucketStockService.replaceTotal(productId, expectedStockQuantity, stockQuantity)) {
            throw InventoryStockChangedException()
        }
        inventory.stockQuantity = stockQuantity
        return InventoryResponse.from(inventory)
    }

    @CacheEvict(cacheNames = ["inventory"], key = "#productId")
    override fun adjustStock(productId: Long, request: InventoryAdjustRequest): InventoryResponse {
        val delta = requireNotNull(request.delta)
        if (delta == 0) throw InventoryInvalidStockAdjustmentException()
        val inventory = inventoryRepository.findByProductIdForUpdate(productId)
            ?.takeIf { it.deletedAt == null }
            ?: throw InventoryNotFoundException()

        if (delta > 0) bucketStockService.restore(productId, delta) else bucketStockService.decrease(productId, -delta)
        return InventoryResponse.from(inventory).copy(stockQuantity = bucketStockService.totalStock(productId))
    }

    @CacheEvict(cacheNames = ["inventory"], key = "#productId")
    override fun decreaseStock(productId: Long, quantity: Int) {
        requirePositiveStockChange(quantity)
        bucketStockService.decrease(productId, quantity)
    }

    @CacheEvict(cacheNames = ["inventory"], key = "#productId")
    override fun increaseStock(productId: Long, quantity: Int) {
        requirePositiveStockChange(quantity)
        restoreStock(productId, quantity)
    }

    private fun requirePositiveStockChange(quantity: Int) {
        if (quantity <= 0) throw InventoryInvalidStockChangeQuantityException()
    }

    @CacheEvict(cacheNames = ["inventory"], key = "#productId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun reserveStock(productId: Long, quantity: Int): String {
        requirePositiveQuantity(quantity)
        return withReserveGate(listOf(productId)) {
            reservationAttempt.inReserveTransaction { lockAll -> reservationAttempt.reserveOne(productId, quantity, lockAll) }
        }
    }

    override fun confirmReservations(reservationIds: List<String>): Boolean {
        if (reservationIds.isEmpty()) return true

        val ids = inventoryReservationRepository.findIdsByReservationIdIn(reservationIds)
        val updatedCount = if (ids.isEmpty()) 0 else inventoryReservationRepository.batchConfirmByCas(
            ids = ids,
            expectedStatuses = CONFIRMABLE,
            updatedAt = LocalDateTime.now()
        )
        if (updatedCount == reservationIds.size) return true

        val locked = if (ids.isEmpty()) emptyList() else inventoryReservationRepository.lockByIds(ids)
        val allConfirmed = locked.size == reservationIds.size &&
            locked.all { it[2].toString() == ReservationStatus.CONFIRMED.name }
        if (allConfirmed) return true
        throw ReservationConfirmFailedException()
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun cancelReservation(reservationId: String) {
        cancelLocked(listOf(reservationId), inventoryReservationRepository::lockCancellable)
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun cancelReservations(reservationIds: List<String>) {
        cancelLocked(reservationIds, inventoryReservationRepository::lockCancellable)
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun cancelConfirmedReservations(reservationIds: List<String>) {
        cancelLocked(reservationIds, inventoryReservationRepository::lockConfirmed)
    }

    private fun cancelLocked(reservationIds: List<String>, lockRows: (List<Long>) -> List<Array<Any>>) {
        if (reservationIds.isEmpty()) return
        cancelGate.withPermit {
            cancelTransaction.executeWithoutResult {
                val ids = inventoryReservationRepository.findIdsByReservationIdIn(reservationIds)
                if (ids.isNotEmpty()) cancelLockedRows(lockRows(ids))
            }
        }
    }

    private fun cancelLockedRows(locked: List<Array<Any>>) {
        if (locked.isEmpty()) return

        inventoryReservationRepository.cancelByIds(locked.map { (it[0] as Number).toLong() }, LocalDateTime.now())

        val stockToRestore = locked
            .groupBy { (it[1] as Number).toLong() }
            .mapValues { (_, rows) -> rows.sumOf { (it[2] as Number).toInt() } }
            .toSortedMap()

        inventoryCacheEvictor.evictInventoryCacheAfterCommit(stockToRestore.keys)
        stockToRestore.forEach { (productId, quantity) -> bucketStockService.restore(productId, quantity) }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun batchReserveStock(items: List<Pair<Long, Int>>): Map<Long, String> {
        items.forEach { (_, quantity) -> requirePositiveQuantity(quantity) }
        return withReserveGate(items.map { it.first }) {
            reservationAttempt.inReserveTransaction { lockAll -> reservationAttempt.batchReserveInTransaction(items, lockAll) }
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun batchReserveStock(items: List<Pair<Long, Int>>, requestKey: String): Map<Long, String> {
        if (requestKey.isBlank() || requestKey.length > InventoryReservation.REQUEST_KEY_MAX_LENGTH) {
            throw InvalidReservationRequestKeyException()
        }
        items.forEach { (_, quantity) -> requirePositiveQuantity(quantity) }
        return requestKeyReservation.reserve(items, requestKey)
    }

    private fun requirePositiveQuantity(quantity: Int) {
        if (quantity <= 0) throw InventoryInvalidQuantityException()
    }

    private fun <T> withReserveGate(productIds: List<Long>, block: () -> T): T =
        reservationGate.withPermits(productIds, block)

    private fun restoreStock(productId: Long, quantity: Int) {
        bucketStockService.restore(productId, quantity)
    }

    companion object {
        private val CONFIRMABLE = listOf(ReservationStatus.RESERVED.name, ReservationStatus.CLAIMED.name)
    }
}
