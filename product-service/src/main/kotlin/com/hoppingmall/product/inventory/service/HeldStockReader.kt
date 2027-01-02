package com.hoppingmall.product.inventory.service

import com.github.benmanes.caffeine.cache.Caffeine
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Component
class HeldStockReader(
    private val bucketStockService: BucketStockService,
    private val inventoryReservationRepository: InventoryReservationRepository,
    transactionManager: PlatformTransactionManager,
    @Value("\${inventory.held.payment-wait-seconds:900}") private val paymentWaitSeconds: Long = 900,
    @Value("\${inventory.held.release-interval-seconds:70}") private val releaseIntervalSeconds: Long = 70,
    @Value("\${inventory.held.release-batch-size:100}") private val releaseBatchSize: Long = 100,
    @Value("\${inventory.held.max-staleness-ms:1000}") maxStalenessMs: Long = 1_000,
    @Value("\${inventory.held.max-wait-ms:500}") private val maxWaitMs: Long = 500,
    @Value("\${inventory.held.max-reads:4}") maxReads: Int = 4,
    @Value("\${inventory.held.max-counted:10000}") private val maxCounted: Long = 10_000
) : DisposableBean {

    private val log = LoggerFactory.getLogger(javaClass)

    private val snapshot = TransactionTemplate(transactionManager).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        timeout = READ_TIMEOUT_SECONDS
    }

    private val recent = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMillis(maxStalenessMs))
        .maximumSize(MAX_REMEMBERED_PRODUCTS)
        .build<Long, Stock>()

    init {
        require(paymentWaitSeconds > 0) { "inventory.held.payment-wait-seconds must be positive" }
        require(releaseIntervalSeconds > 0) { "inventory.held.release-interval-seconds must be positive" }
        require(releaseBatchSize > 0) { "inventory.held.release-batch-size must be positive" }
        require(maxStalenessMs > 0) { "inventory.held.max-staleness-ms must be positive" }
        require(maxWaitMs > 0) { "inventory.held.max-wait-ms must be positive" }
        require(maxReads > 0) { "inventory.held.max-reads must be positive" }
        require(maxCounted > 0) { "inventory.held.max-counted must be positive" }
    }

    private val readers = ThreadPoolExecutor(maxReads, maxReads, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(maxReads * QUEUED_PER_READ))

    fun shortOf(items: List<Pair<Long, Int>>): List<ShortStock> = try {
        val quantities = items.toMap()
        val known = recent.getAllPresent(quantities.keys).filter { (productId, stock) -> stock.mayCoverLater(quantities.getValue(productId)) }
        val stocks = known + readInTime(quantities - known.keys)
        quantities.mapNotNull { (productId, quantity) -> stocks[productId]?.shortOf(productId, quantity) }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        emptyList()
    } catch (e: Exception) {
        log.warn("결제를 기다리는 재고를 읽지 못해 알리지 않음: productIds={}, error={}", items.map { it.first }, e.toString())
        emptyList()
    }

    override fun destroy() {
        readers.shutdownNow()
    }

    private fun readInTime(quantities: Map<Long, Int>): Map<Long, Stock> {
        if (quantities.isEmpty()) return emptyMap()
        val reading = readers.submit(Callable { read(quantities) })
        try {
            return reading.get(maxWaitMs, TimeUnit.MILLISECONDS)
        } finally {
            reading.cancel(true)
        }
    }

    private fun read(quantities: Map<Long, Int>): Map<Long, Stock> {
        val stocks = snapshot.execute {
            val short = bucketStockService.committedStocks(quantities.keys).filter { (productId, total) -> total < quantities.getValue(productId) }
            val held = if (short.isEmpty()) emptyMap() else inventoryReservationRepository.sumHeldByProduct(short.keys).associateBy { it.productId }
            val releases = if (held.isEmpty()) 0 else inventoryReservationRepository.countHeldUpTo(maxCounted + 1)
            short.mapValues { (productId, total) ->
                val holding = held[productId]
                Stock(total, holding?.quantity ?: 0, holding?.let { releasedBy(it.latestCreatedAt, releases) })
            }
        }.orEmpty()
        recent.putAll(stocks)
        return stocks
    }

    private fun releasedBy(latestCreatedAt: LocalDateTime, releases: Long): LocalDateTime? {
        if (releases > maxCounted) return null
        val scans = 1 + (releases + releaseBatchSize - 1) / releaseBatchSize
        return latestCreatedAt.plusSeconds(paymentWaitSeconds + releaseIntervalSeconds * scans)
    }

    data class ShortStock(val productId: Long, val heldQuantity: Long, val mayReturn: Boolean, val heldUntil: LocalDateTime?)

    private data class Stock(val total: Long, val held: Long, val heldUntil: LocalDateTime?) {

        fun mayCoverLater(quantity: Int): Boolean = total < quantity && total + held >= quantity

        fun shortOf(productId: Long, quantity: Int): ShortStock? =
            if (total >= quantity) null
            else ShortStock(productId, held, mayCoverLater(quantity), heldUntil?.takeIf { it.isAfter(LocalDateTime.now()) })
    }

    private companion object {
        const val READ_TIMEOUT_SECONDS = 1
        const val MAX_REMEMBERED_PRODUCTS = 1_000L
        const val QUEUED_PER_READ = 3
    }
}
