package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.InventoryBucket
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.cache.support.SimpleCacheManager
import org.springframework.test.context.TestPropertySource
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

@TestPropertySource(properties = ["inventory.cache.evict-async=false"])
abstract class InventoryReserveCacheScenarios : MySqlIntegrationTestSupport() {

    @Autowired
    protected lateinit var inventoryCommandService: InventoryCommandService

    @Autowired
    protected lateinit var inventoryQueryService: InventoryQueryService

    @Autowired
    protected lateinit var inventoryRepository: InventoryRepository

    @Autowired
    private lateinit var cacheManager: CacheManager

    @Autowired
    private lateinit var asyncEvictorProvider: ObjectProvider<InventoryCacheAsyncEvictor>

    private var originalCaches: List<Cache>? = null

    protected abstract fun seedStock(productId: Long, total: Int)

    protected abstract fun committedStockSql(): String

    @AfterEach
    fun restoreCaches() {
        originalCaches?.let { replaceCaches(it) }
        originalCaches = null
    }

    @Test
    fun 배치_예약_뒤_재고를_조회하면_줄어든_수량이_보인다() {
        seedStock(PRODUCT_A, 10)
        seedStock(PRODUCT_B, 20)
        assertThat(inventoryQueryService.getStock(PRODUCT_A).stockQuantity).isEqualTo(10)
        assertThat(inventoryQueryService.getStock(PRODUCT_B).stockQuantity).isEqualTo(20)

        inventoryCommandService.batchReserveStock(listOf(PRODUCT_A to 3, PRODUCT_B to 5))

        assertThat(inventoryQueryService.getStock(PRODUCT_A).stockQuantity).isEqualTo(7)
        assertThat(inventoryQueryService.getStock(PRODUCT_B).stockQuantity).isEqualTo(15)
    }

    @Test
    fun 배치_예약의_캐시_삭제는_예약이_커밋된_뒤에_실행된다() {
        seedStock(PRODUCT_A, 10)
        seedStock(PRODUCT_B, 20)
        val evictions = recordInventoryEvictions()

        inventoryCommandService.batchReserveStock(listOf(PRODUCT_B to 5, PRODUCT_A to 3))

        assertThat(evictions).containsExactlyInAnyOrder(Eviction(PRODUCT_A, 7), Eviction(PRODUCT_B, 15))
    }

    @Test
    fun 배치_예약이_재고_부족으로_실패하면_캐시를_지우지_않는다() {
        seedStock(PRODUCT_A, 10)
        seedStock(PRODUCT_B, 1)
        assertThat(inventoryQueryService.getStock(PRODUCT_A).stockQuantity).isEqualTo(10)
        val evictions = recordInventoryEvictions()

        assertThatThrownBy { inventoryCommandService.batchReserveStock(listOf(PRODUCT_A to 3, PRODUCT_B to 5)) }
            .isInstanceOf(InventoryInsufficientStockException::class.java)

        assertThat(evictions).isEmpty()
        assertThat(inventoryQueryService.getStock(PRODUCT_A).stockQuantity).isEqualTo(10)
    }

    @Test
    fun 단건_예약_뒤_재고를_조회하면_줄어든_수량이_보인다() {
        seedStock(PRODUCT_A, 10)
        assertThat(inventoryQueryService.getStock(PRODUCT_A).stockQuantity).isEqualTo(10)

        inventoryCommandService.reserveStock(PRODUCT_A, 3)

        assertThat(inventoryQueryService.getStock(PRODUCT_A).stockQuantity).isEqualTo(7)
    }

    @Test
    fun 비동기_삭제를_끄면_비동기_삭제기가_만들어지지_않는다() {
        assertThat(asyncEvictorProvider.getIfAvailable()).isNull()
    }

    private fun recordInventoryEvictions(): List<Eviction> {
        val evictions = Collections.synchronizedList(mutableListOf<Eviction>())
        val manager = cacheManager as SimpleCacheManager
        val caches = manager.cacheNames.map { manager.getCache(it)!! }
        originalCaches = caches
        replaceCaches(
            caches.map { cache ->
                if (cache.name == INVENTORY_CACHE) EvictionRecordingCache(cache) { key -> evictions.add(Eviction(key, committedStock(key))) } else cache
            }
        )
        return evictions
    }

    private fun replaceCaches(caches: List<Cache>) {
        val manager = cacheManager as SimpleCacheManager
        manager.setCaches(caches)
        manager.initializeCaches()
    }

    private fun committedStock(productId: Long): Int =
        executor.submit<Int> {
            jdbcTemplate.queryForObject(committedStockSql(), Int::class.java, productId)!!
        }.get(30, TimeUnit.SECONDS)

    private data class Eviction(val productId: Long, val stockSeenByOtherConnection: Int)

    private class EvictionRecordingCache(private val delegate: Cache, private val onEvict: (Long) -> Unit) : Cache {
        override fun getName(): String = delegate.name
        override fun getNativeCache(): Any = delegate.nativeCache
        override fun get(key: Any): Cache.ValueWrapper? = delegate.get(key)
        override fun <T : Any?> get(key: Any, type: Class<T>?): T? = delegate.get(key, type)
        override fun <T : Any?> get(key: Any, valueLoader: Callable<T>): T? = delegate.get(key, valueLoader)
        override fun put(key: Any, value: Any?) = delegate.put(key, value)
        override fun clear() = delegate.clear()
        override fun evict(key: Any) {
            onEvict(key as Long)
            delegate.evict(key)
        }
    }

    companion object {
        private const val INVENTORY_CACHE = "inventory"
        private const val PRODUCT_A = 6001L
        private const val PRODUCT_B = 6002L
    }
}

@DisplayName("single 모드 재고 예약 뒤 재고 캐시 MySQL 통합 테스트 (비동기 삭제 끔)")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SingleInventoryReserveCacheMySqlIntegrationTest : InventoryReserveCacheScenarios() {

    override fun seedStock(productId: Long, total: Int) {
        inventoryRepository.saveAndFlush(Inventory.create(productId = productId, stockQuantity = total))
    }

    override fun committedStockSql(): String = "SELECT stock_quantity FROM inventories WHERE product_id = ?"
}

@DisplayName("bucket 모드 재고 예약 뒤 재고 캐시 MySQL 통합 테스트 (비동기 삭제 끔)")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=64"])
class BucketInventoryReserveCacheMySqlIntegrationTest : InventoryReserveCacheScenarios() {

    override fun seedStock(productId: Long, total: Int) {
        inventoryRepository.saveAndFlush(Inventory.create(productId = productId, stockQuantity = total))
        (0 until 8).forEach { bucketNo ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
                productId, bucketNo, InventoryBucket.shareOf(total, 8, bucketNo)
            )
        }
    }

    override fun committedStockSql(): String = "SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?"
}
