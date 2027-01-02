package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.dto.request.InventoryUpdateRequest
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.InventoryStockChangedException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.hoppingmall.product.support.reserveStock
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("취소, 예약, 재고 변경, 만료가 섞일 때 교착과 재고 어긋남이 없는지 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(
    properties = ["inventory.mode=bucket", "inventory.bucket.count=2", "inventory.semaphore.permits=64", "inventory.cancel.wait-ms=60000"]
)
class RestoreLockOrderMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var commandService: InventoryCommandService

    @Autowired
    private lateinit var bucketStockService: BucketStockService

    @Autowired
    private lateinit var reservationRepository: InventoryReservationRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    private val adjusted = ConcurrentHashMap(PRODUCTS.associateWith { AtomicInteger() })

    @Test
    fun 여러_상품_취소와_전체_잠금_예약과_재고_변경과_만료가_섞여도_교착이_없고_재고와_예약의_합이_맞는다() {
        PRODUCTS.forEach { seed(it) }
        val deadlocksBefore = deadlocks()
        val rowWaitsBefore = rowLockWaits()
        val fallbacksBefore = fallbacks()
        val open = ConcurrentLinkedQueue<List<String>>()
        val failures = ConcurrentLinkedQueue<Throwable>()

        val workers = listOf(
            worker(failures) { round -> reserveAndKeep(open, PRODUCTS.map { it to 1 + round % 3 }) },
            worker(failures) { round -> reserveAndKeep(open, PRODUCTS.reversed().map { it to 1 + round % 2 }) },
            worker(failures) { cancelReservedInReverseOrder() },
            worker(failures) { round -> reserveAndKeep(open, listOf(PRODUCTS[round % PRODUCTS.size] to LARGE_QUANTITY)) },
            worker(failures) { open.poll()?.let { commandService.cancelReservations(it) } },
            worker(failures) { open.poll()?.let { commandService.cancelReservations(it.reversed()) } },
            worker(failures) { round -> increase(PRODUCTS[round % PRODUCTS.size]) },
            worker(failures) { round -> replaceTotal(PRODUCTS[round % PRODUCTS.size]) },
            worker(failures) { round -> if (round % 5 == 0) expireSome(open) }
        )
        workers.forEach { assertThat(it.await(60, TimeUnit.SECONDS)).isTrue() }

        assertThat(failures).isEmpty()
        assertThat(deadlocks() - deadlocksBefore).isZero()
        assertThat(rowLockWaits() - rowWaitsBefore).isPositive()
        assertThat(fallbacks() - fallbacksBefore).isPositive()
        assertConserved()

        open.forEach { commandService.cancelReservations(it) }
        assertConserved()
        assertThat(PRODUCTS.sumOf { heldBy(it) }).isZero()
    }

    private fun assertConserved() {
        PRODUCTS.forEach { productId ->
            assertThat(stockOf(productId) + heldBy(productId)).isEqualTo(INITIAL_STOCK + adjusted.getValue(productId).get())
        }
    }

    private fun worker(failures: ConcurrentLinkedQueue<Throwable>, action: (Int) -> Unit): CountDownLatch {
        val done = CountDownLatch(1)
        executor.submit {
            try {
                repeat(ROUNDS) { action(it) }
            } catch (e: Throwable) {
                failures.add(e)
            } finally {
                done.countDown()
            }
        }
        return done
    }

    private fun reserveAndKeep(open: ConcurrentLinkedQueue<List<String>>, items: List<Pair<Long, Int>>) {
        try {
            open.add(commandService.batchReserveStock(items, UUID.randomUUID().toString()).values.toList())
        } catch (e: InventoryInsufficientStockException) {
            open.poll()?.let { commandService.cancelReservations(it) }
        }
    }

    private fun cancelReservedInReverseOrder() {
        val reservationIds = PRODUCTS.reversed().mapNotNull {
            try {
                commandService.reserveStock(it, 1)
            } catch (e: InventoryInsufficientStockException) {
                null
            }
        }
        commandService.cancelReservations(reservationIds)
    }

    private fun increase(productId: Long) {
        commandService.increaseStock(productId, 1)
        adjusted.getValue(productId).incrementAndGet()
    }

    private fun replaceTotal(productId: Long) {
        val seen = stockOf(productId)
        try {
            commandService.updateStock(productId, InventoryUpdateRequest(stockQuantity = seen + 1, expectedStockQuantity = seen))
            adjusted.getValue(productId).incrementAndGet()
        } catch (e: InventoryStockChangedException) {
            return
        }
    }

    private fun expireSome(open: ConcurrentLinkedQueue<List<String>>) {
        repeat(2) {
            open.poll()?.forEach {
                jdbcTemplate.update(
                    "UPDATE inventory_reservations SET expires_at = ? WHERE reservation_id = ?", LocalDateTime.now().minusMinutes(1), it
                )
            }
        }
        val result = ReservationLinkCheckJob(
            reservationRepository, bucketStockService,
            object : ReservationLinkPort {
                override fun check(reservationIds: List<String>) = ReservationLinkPort.LinkResult(emptyList(), reservationIds)
            },
            transactionManager, SimpleMeterRegistry(), 500, 2_500, 600, 24
        ).runCycle(LocalDateTime.now())
        assertThat(result.failed).isFalse()
    }

    private fun seed(productId: Long) {
        jdbcTemplate.update(
            "INSERT INTO inventories (product_id, stock_quantity, created_at, updated_at) VALUES (?, ?, NOW(), NOW())", productId, INITIAL_STOCK
        )
        repeat(2) { bucketNo ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)", productId, bucketNo, INITIAL_STOCK / 2
            )
        }
    }

    private fun stockOf(productId: Long): Int =
        jdbcTemplate.queryForObject("SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, productId)!!

    private fun heldBy(productId: Long): Int =
        jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(quantity), 0) FROM inventory_reservations WHERE product_id = ? AND status = 'RESERVED'", Int::class.java, productId
        )!!

    private fun deadlocks(): Long =
        jdbcTemplate.queryForObject("SELECT `COUNT` FROM information_schema.INNODB_METRICS WHERE NAME = 'lock_deadlocks'", Long::class.java)!!

    private fun rowLockWaits(): Long =
        jdbcTemplate.queryForObject(
            "SELECT VARIABLE_VALUE FROM performance_schema.global_status WHERE VARIABLE_NAME = 'Innodb_row_lock_waits'", Long::class.java
        )!!

    private fun fallbacks(): Double = meterRegistry.counter("inventory.reserve.fallback").count()

    companion object {
        private val PRODUCTS = listOf(91_602L, 91_603L, 91_604L)
        private const val INITIAL_STOCK = 20
        private const val LARGE_QUANTITY = 11
        private const val ROUNDS = 150
    }
}
