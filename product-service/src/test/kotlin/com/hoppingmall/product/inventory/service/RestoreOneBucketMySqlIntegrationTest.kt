package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.dto.request.InventoryAdjustRequest
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.InventoryNotFoundException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.hoppingmall.product.support.reserveStock
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.time.LocalDateTime
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@DisplayName("재고 복원이 버킷 하나만 잠그는지 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=64"])
class RestoreOneBucketMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var commandService: InventoryCommandService

    @Autowired
    private lateinit var bucketStockService: BucketStockService

    @Autowired
    private lateinit var reservationRepository: InventoryReservationRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @Test
    fun 다른_일곱_버킷이_잠겨_있어도_취소가_남은_버킷에_복원하고_끝난다() {
        seed(PRODUCT, List(8) { 10 })
        val reservationId = commandService.reserveStock(PRODUCT, 3)
        setStocks(PRODUCT, listOf(1, 2, 3, 4, 5, 50, 6, 7))

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT, (0..7) - 5)

            inBackground { commandService.cancelReservations(listOf(reservationId)) }.get(10, TimeUnit.SECONDS)

            assertThat(stocks(PRODUCT)).isEqualTo(listOf(1, 2, 3, 4, 5, 53, 6, 7))
        }
    }

    @Test
    fun 여덟_버킷이_모두_잠겨_있으면_가장_적은_버킷_하나만_기다리고_그_버킷이_풀리면_끝난다() {
        seed(PRODUCT, listOf(9, 8, 1, 7, 6, 5, 4, 3))

        withConnectionOutsidePool { smallestHolder ->
            withConnectionOutsidePool { othersHolder ->
                lockBuckets(smallestHolder, PRODUCT, listOf(2))
                lockBuckets(othersHolder, PRODUCT, (0..7) - 2)
                val restore = inBackground { restoreInTransaction(PRODUCT, 4) }
                awaitBucketWaits(1)

                assertThat(waitedBuckets()).containsExactly(2 to PRODUCT)
                assertThat(locksOfWaitingTransactions()).isEmpty()
                assertThat(restore.isDone).isFalse()

                smallestHolder.rollback()
                restore.get(10, TimeUnit.SECONDS)
            }
        }

        assertThat(stocks(PRODUCT)).isEqualTo(listOf(9, 8, 5, 7, 6, 5, 4, 3))
    }

    @Test
    fun 잠기지_않은_버킷_가운데_가장_적은_버킷에_복원한다() {
        seed(PRODUCT, listOf(9, 8, 1, 7, 2, 5, 3, 6))

        restoreInTransaction(PRODUCT, 1)
        assertThat(stocks(PRODUCT)).isEqualTo(listOf(9, 8, 2, 7, 2, 5, 3, 6))

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT, listOf(2, 4))
            inBackground { restoreInTransaction(PRODUCT, 10) }.get(10, TimeUnit.SECONDS)
        }
        assertThat(stocks(PRODUCT)).isEqualTo(listOf(9, 8, 2, 7, 2, 5, 13, 6))
    }

    @Test
    fun 셀러의_재고_늘리기와_재고_더하기도_버킷_하나만_바꾼다() {
        seed(PRODUCT, listOf(9, 8, 1, 7, 6, 5, 4, 3))

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT, (0..7) - 2)
            inBackground {
                commandService.increaseStock(PRODUCT, 4)
                commandService.adjustStock(PRODUCT, InventoryAdjustRequest(delta = 5))
            }.get(10, TimeUnit.SECONDS)
        }

        assertThat(stocks(PRODUCT)).isEqualTo(listOf(9, 8, 10, 7, 6, 5, 4, 3))
    }

    @Test
    fun 여러_상품_취소는_요청_순서와_상관없이_상품_번호_순으로_상품마다_버킷_하나만_잠근다() {
        seed(PRODUCT, List(8) { 10 })
        seed(LATER_PRODUCT, List(8) { 10 })
        val reservationIds = listOf(LATER_PRODUCT, PRODUCT, LATER_PRODUCT, PRODUCT).map { commandService.reserveStock(it, 1) }
        setStocks(PRODUCT, listOf(9, 8, 7, 6, 5, 4, 4, 9))
        setStocks(LATER_PRODUCT, listOf(9, 9, 9, 4, 9, 9, 9, 9))

        withConnectionOutsidePool { firstHolder ->
            withConnectionOutsidePool { laterHolder ->
                lockBuckets(firstHolder, PRODUCT, (0..7).toList())
                lockBuckets(laterHolder, LATER_PRODUCT, (0..7).toList())
                val cancel = inBackground { commandService.cancelReservations(reservationIds) }
                awaitBucketWaits(1)
                assertThat(waitedBuckets()).containsExactly(5 to PRODUCT)
                assertThat(locksOfWaitingTransactions()).isEmpty()

                firstHolder.rollback()
                awaitWaitingOn(3 to LATER_PRODUCT)
                assertThat(locksOfWaitingTransactions()).containsExactly(5 to PRODUCT)

                laterHolder.rollback()
                cancel.get(10, TimeUnit.SECONDS)
            }
        }

        assertThat(stocks(PRODUCT)).isEqualTo(listOf(9, 8, 7, 6, 5, 6, 4, 9))
        assertThat(stocks(LATER_PRODUCT)).isEqualTo(listOf(9, 9, 9, 6, 9, 9, 9, 9))
    }

    @Test
    fun 한_상품의_예약_여러_건을_한_번에_만료해도_버킷_하나에_한_번만_복원한다() {
        seed(PRODUCT, List(8) { 10 })
        repeat(5) { commandService.reserveStock(PRODUCT, 2) }
        jdbcTemplate.update("UPDATE inventory_reservations SET expires_at = ?", LocalDateTime.now().minusMinutes(1))
        setStocks(PRODUCT, listOf(9, 8, 7, 1, 5, 4, 4, 9))

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT, listOf(0))
            val result = inBackground { linkCheckJob().runCycle(LocalDateTime.now()) }.get(10, TimeUnit.SECONDS)
            assertThat(result.aborted).isEqualTo(5)
        }

        assertThat(stocks(PRODUCT)).isEqualTo(listOf(9, 8, 7, 11, 5, 4, 4, 9))
    }

    @Test
    fun 품절을_판단하려고_버킷을_차례로_잠그는_동안_커밋된_복원은_남은_재고로_센다() {
        seed(PRODUCT, List(8) { 0 })
        val reservationId = reservationOf(PRODUCT, 2)

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT, listOf(4))
            val reserve = inBackground { commandService.batchReserveStock(listOf(PRODUCT to 2), "during-lock-all") }
            awaitWaitingOn(4 to PRODUCT)
            assertThat(locksOfWaitingTransactions()).containsExactlyInAnyOrder(0 to PRODUCT, 1 to PRODUCT, 2 to PRODUCT, 3 to PRODUCT)

            inBackground { commandService.cancelReservations(listOf(reservationId)) }.get(10, TimeUnit.SECONDS)
            assertThat(stocks(PRODUCT)).isEqualTo(listOf(0, 0, 0, 0, 0, 2, 0, 0))
            assertThat(reserve.isDone).isFalse()

            holder.rollback()
            assertThat(reserve.get(10, TimeUnit.SECONDS)).containsKey(PRODUCT)
        }

        assertThat(stocks(PRODUCT).sum()).isZero()
    }

    @Test
    fun 판단_앞에_커밋된_복원은_작은_조각이라도_합쳐서_팔고_남은_재고가_없을_때만_품절이다() {
        seed(PRODUCT, List(8) { 0 })
        val reservationIds = List(3) { reservationOf(PRODUCT, 1) }
        reservationIds.forEach { commandService.cancelReservations(listOf(it)) }
        assertThat(stocks(PRODUCT).count { it > 0 }).isEqualTo(3)

        commandService.batchReserveStock(listOf(PRODUCT to 3), "collects-pieces")

        assertThatThrownBy { commandService.batchReserveStock(listOf(PRODUCT to 1), "sold-out") }
            .isInstanceOf(InventoryInsufficientStockException::class.java)
    }

    @Test
    fun 버킷_행이_없는_상품은_재고_행을_나눠_버킷을_만든_뒤_복원한다() {
        jdbcTemplate.update(
            "INSERT INTO inventories (product_id, stock_quantity, created_at, updated_at) VALUES (?, 17, NOW(), NOW())", PRODUCT
        )

        restoreInTransaction(PRODUCT, 5)

        assertThat(stocks(PRODUCT)).isEqualTo(listOf(3, 7, 2, 2, 2, 2, 2, 2))
        assertThatThrownBy { restoreInTransaction(LATER_PRODUCT, 1) }.isInstanceOf(InventoryNotFoundException::class.java)
    }

    @Test
    fun 버킷이_여덟보다_적은_상품은_있는_버킷_가운데_가장_적은_곳에_복원한다() {
        seed(PRODUCT, listOf(5, 2, 4))

        restoreInTransaction(PRODUCT, 6)

        assertThat(stocks(PRODUCT)).isEqualTo(listOf(5, 8, 4))
    }

    @Test
    fun 같은_페이지에_쓰기가_몰려_LOCK_DATA가_비는_순간이_있어도_잠긴_버킷을_빠짐없이_읽는다() {
        seed(PRODUCT, List(8) { 10 })
        seed(LATER_PRODUCT, List(8) { 10 })
        val stopped = AtomicBoolean(false)

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT, (0..7).toList())
            val holderThread = holder.createStatement().use { statement ->
                statement.executeQuery("SELECT PS_CURRENT_THREAD_ID()").use { it.next(); it.getLong(1) }
            }
            val writers = (0..2).map { bucketNo ->
                inBackground {
                    while (!stopped.get()) {
                        jdbcTemplate.update(
                            "UPDATE inventory_buckets SET stock_quantity = stock_quantity + 1 WHERE product_id = ? AND bucket_no = ?",
                            LATER_PRODUCT, bucketNo
                        )
                    }
                }
            }
            try {
                repeat(300) {
                    assertThat(
                        bucketLocks(
                            "SELECT LOCK_DATA FROM performance_schema.data_locks WHERE $BUCKET_ROWS AND THREAD_ID = $holderThread"
                        )
                    ).containsExactlyInAnyOrderElementsOf((0..7).map { it to PRODUCT })
                }
            } finally {
                stopped.set(true)
            }
            writers.forEach { it.get(10, TimeUnit.SECONDS) }
        }
    }

    private fun restoreInTransaction(productId: Long, quantity: Int) {
        transactionTemplate.executeWithoutResult { bucketStockService.restore(productId, quantity) }
    }

    private fun <T> inBackground(action: () -> T): Future<T> = executor.submit<T> { action() }

    private fun lockBuckets(connection: Connection, productId: Long, bucketNos: List<Int>) {
        connection.prepareStatement(
            "SELECT stock_quantity FROM inventory_buckets WHERE product_id = ? AND bucket_no = ? FOR UPDATE"
        ).use { statement ->
            bucketNos.forEach { bucketNo ->
                statement.setLong(1, productId)
                statement.setInt(2, bucketNo)
                assertThat(statement.executeQuery().next()).isTrue()
            }
        }
    }

    private fun awaitBucketWaits(count: Int) = await("버킷 잠금 대기 ${count}건") { waitedBuckets().size == count }

    private fun awaitWaitingOn(bucket: Pair<Int, Long>) = await("버킷 $bucket 잠금 대기") { waitedBuckets() == listOf(bucket) }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("$what 상태가 되지 않았다: ${waitedBuckets()}")
            Thread.onSpinWait()
        }
    }

    private fun waitedBuckets(): List<Pair<Int, Long>> =
        bucketLocks("SELECT LOCK_DATA FROM performance_schema.data_locks WHERE $BUCKET_ROWS AND LOCK_STATUS = 'WAITING'")

    private fun locksOfWaitingTransactions(): List<Pair<Int, Long>> =
        bucketLocks(
            """
            SELECT LOCK_DATA FROM performance_schema.data_locks WHERE $BUCKET_ROWS AND LOCK_STATUS = 'GRANTED'
            AND ENGINE_TRANSACTION_ID IN (
                SELECT ENGINE_TRANSACTION_ID FROM performance_schema.data_locks WHERE $BUCKET_ROWS AND LOCK_STATUS = 'WAITING'
            )
            """.trimIndent()
        )

    private fun bucketLocks(sql: String): List<Pair<Int, Long>> =
        locksWithData(sql).map { lock ->
            val (bucketNo, productId) = lock["LOCK_DATA"].toString().split(",").map { it.trim().toLong() }
            bucketNo.toInt() to productId
        }

    private fun reservationOf(productId: Long, quantity: Int): String {
        jdbcTemplate.update("UPDATE inventory_buckets SET stock_quantity = ? WHERE product_id = ? AND bucket_no = 0", quantity, productId)
        return commandService.reserveStock(productId, quantity)
    }

    private fun linkCheckJob() = ReservationLinkCheckJob(
        reservationRepository, bucketStockService,
        object : ReservationLinkPort {
            override fun check(reservationIds: List<String>) = ReservationLinkPort.LinkResult(emptyList(), reservationIds)
        },
        transactionManager, SimpleMeterRegistry(), 500, 2_500, 600, 24
    )

    private fun seed(productId: Long, stocks: List<Int>) {
        jdbcTemplate.update(
            "INSERT INTO inventories (product_id, stock_quantity, created_at, updated_at) VALUES (?, ?, NOW(), NOW())",
            productId, stocks.sum()
        )
        stocks.forEachIndexed { bucketNo, stock ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)", productId, bucketNo, stock
            )
        }
    }

    private fun setStocks(productId: Long, stocks: List<Int>) {
        stocks.forEachIndexed { bucketNo, stock ->
            jdbcTemplate.update(
                "UPDATE inventory_buckets SET stock_quantity = ? WHERE product_id = ? AND bucket_no = ?", stock, productId, bucketNo
            )
        }
    }

    private fun stocks(productId: Long): List<Int> =
        jdbcTemplate.queryForList(
            "SELECT stock_quantity FROM inventory_buckets WHERE product_id = ? ORDER BY bucket_no", Int::class.java, productId
        )

    companion object {
        private const val PRODUCT = 91_402L
        private const val LATER_PRODUCT = 91_403L
        private const val BUCKET_ROWS = "OBJECT_SCHEMA = DATABASE() AND OBJECT_NAME = 'inventory_buckets' AND LOCK_TYPE = 'RECORD'"
    }
}
