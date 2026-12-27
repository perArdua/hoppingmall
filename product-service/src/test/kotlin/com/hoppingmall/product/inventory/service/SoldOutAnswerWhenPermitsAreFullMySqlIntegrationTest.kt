package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketLocker
import com.hoppingmall.product.inventory.domain.repository.InventoryBucketRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.dto.request.InventoryAdjustRequest
import com.hoppingmall.product.inventory.dto.request.InventoryUpdateRequest
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.DefaultTransactionDefinition
import java.sql.Connection
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("허가가 찬 상품의 재고 부족 응답 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=2"])
class SoldOutAnswerWhenPermitsAreFullMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var commandService: InventoryCommandService

    @Autowired
    private lateinit var reservationGate: InventoryReservationGate

    @Autowired
    private lateinit var reservationAttempt: InventoryReservationAttempt

    @Autowired
    private lateinit var bucketStockService: BucketStockService

    @Autowired
    private lateinit var bucketRepository: InventoryBucketRepository

    @Autowired
    private lateinit var bucketLocker: InventoryBucketLocker

    @Autowired
    private lateinit var reservationRepository: InventoryReservationRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @Test
    fun 품절을_확인하는_예약들이_허가를_다_쥔_동안_온_예약은_혼잡이_아니라_재고_부족을_받는다() {
        seed(PRODUCT, List(8) { 0 })
        val before = counts()

        val holders = whileBucketsLocked(PRODUCT) {
            val pending = holdPermitsWithReserves(PRODUCT)

            assertThat(outcome(PRODUCT to 1)).isEqualTo(SOLD_OUT)
            assertThat(pending).noneMatch { it.isDone }
            assertThat(counts() - before).isEqualTo(Counts(queueFull = 1, soldOutAfterBusy = 1, insufficient = 0))
            pending
        }

        assertThat(holders.map { it.get(30, TimeUnit.SECONDS) }).containsOnly(SOLD_OUT)
        assertThat(counts() - before).isEqualTo(Counts(queueFull = 1, soldOutAfterBusy = 1, insufficient = 2))
        assertThat(reservationCount()).isZero()
    }

    @Test
    fun 마지막_재고가_팔린_뒤_몰려온_예약은_허가를_얻든_못_얻든_모두_재고_부족을_받는다() {
        seed(PRODUCT, listOf(1, 1, 1, 0, 0, 0, 0, 0))
        repeat(3) { assertThat(outcome(PRODUCT to 1)).isEqualTo(RESERVED) }
        val before = counts()

        val (refused, holders) = whileBucketsLocked(PRODUCT) {
            val pending = holdPermitsWithReserves(PRODUCT)
            simultaneously(BURST) { outcome(PRODUCT to 1) } to pending
        }

        assertThat(refused).hasSize(BURST).containsOnly(SOLD_OUT)
        assertThat(holders.map { it.get(30, TimeUnit.SECONDS) }).containsOnly(SOLD_OUT)
        assertThat(counts() - before).isEqualTo(Counts(queueFull = BURST, soldOutAfterBusy = BURST, insufficient = 2))
        assertThat(reservationCount()).isEqualTo(3)
    }

    @Test
    fun 마지막_재고를_잡은_예약이_커밋되기_전에는_혼잡이고_커밋된_뒤에는_재고_부족이다() {
        seed(PRODUCT, listOf(1, 0, 0, 0, 0, 0, 0, 0))

        whilePermitsFull(PRODUCT) {
            withConnectionOutsidePool { reserving ->
                addStock(reserving, PRODUCT, -1)
                assertThat(outcome(PRODUCT to 1)).isEqualTo(BUSY)

                reserving.commit()
                assertThat(outcome(PRODUCT to 1)).isEqualTo(SOLD_OUT)
            }
        }
    }

    @Test
    fun 되돌아오는_재고가_커밋되기_전에는_재고_부족이고_커밋된_뒤에는_재고_부족이라고_하지_않는다() {
        seed(PRODUCT, List(8) { 0 })

        whilePermitsFull(PRODUCT) {
            withConnectionOutsidePool { restoring ->
                addStock(restoring, PRODUCT, 1)
                assertThat(outcome(PRODUCT to 1)).isEqualTo(SOLD_OUT)

                restoring.commit()
                assertThat(outcome(PRODUCT to 1)).isEqualTo(BUSY)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["예약 취소", "예약 만료", "재고 더하기", "셀러의 재고 늘리기", "셀러의 수량 바꾸기"])
    fun 재고_부족을_받은_구매자는_재고가_돌아오면_같은_요청_키로_살_수_있다(way: String) {
        jdbcTemplate.update(
            "INSERT INTO inventories (product_id, stock_quantity, created_at, updated_at) VALUES (?, 1, NOW(6), NOW(6))", PRODUCT
        )
        seed(PRODUCT, listOf(1, 0, 0, 0, 0, 0, 0, 0))
        val sold = commandService.batchReserveStock(listOf(PRODUCT to 1), newKey()).getValue(PRODUCT)
        val buyerKey = newKey()

        whilePermitsFull(PRODUCT) {
            assertThat(outcome(PRODUCT to 1, key = buyerKey)).isEqualTo(SOLD_OUT)
            when (way) {
                "예약 취소" -> commandService.cancelReservations(listOf(sold))
                "예약 만료" -> expire(sold)
                "재고 더하기" -> commandService.increaseStock(PRODUCT, 1)
                "셀러의 재고 늘리기" -> commandService.adjustStock(PRODUCT, InventoryAdjustRequest(delta = 1))
                else -> commandService.updateStock(PRODUCT, InventoryUpdateRequest(stockQuantity = 1, expectedStockQuantity = 0))
            }
            assertThat(outcome(PRODUCT to 1, key = buyerKey)).isEqualTo(BUSY)
        }

        assertThat(outcome(PRODUCT to 1, key = buyerKey)).isEqualTo(RESERVED)
    }

    @Test
    fun 버킷_행이_없거나_모자란_상품은_재고_부족이라고_하지_않는다() {
        jdbcTemplate.update(
            "INSERT INTO inventories (product_id, stock_quantity, created_at, updated_at) VALUES (?, 10, NOW(6), NOW(6))", PRODUCT
        )
        seed(OTHER_PRODUCT, List(7) { 0 })

        whilePermitsFull(PRODUCT, OTHER_PRODUCT) {
            assertThat(outcome(PRODUCT to 1)).isEqualTo(BUSY)
            assertThat(outcome(OTHER_PRODUCT to 1)).isEqualTo(BUSY)
        }

        assertThat(outcome(PRODUCT to 1)).isEqualTo(RESERVED)
    }

    @Test
    fun 한_버킷으로는_모자라도_버킷의_합이_수량만큼_있으면_재고_부족이_아니다() {
        seed(PRODUCT, List(8) { 1 })

        whilePermitsFull(PRODUCT) {
            assertThat(outcome(PRODUCT to 3)).isEqualTo(BUSY)
            assertThat(outcome(PRODUCT to 8)).isEqualTo(BUSY)
            assertThat(outcome(PRODUCT to 9)).isEqualTo(SOLD_OUT)
        }
    }

    @Test
    fun 버킷의_합이_정수_범위를_넘는_상품을_재고_부족이라고_하지_않는다() {
        seed(PRODUCT, List(8) { Int.MAX_VALUE / 7 })

        whilePermitsFull(PRODUCT) {
            assertThat(outcome(PRODUCT to 1)).isEqualTo(BUSY)
        }
    }

    @Test
    fun 여러_상품을_함께_예약하면_어느_상품의_허가가_찼든_하나라도_모자라면_재고_부족이다() {
        seed(PRODUCT, List(8) { 5 })
        seed(OTHER_PRODUCT, List(8) { 0 })
        seed(THIRD_PRODUCT, List(8) { 5 })

        whilePermitsFull(PRODUCT) {
            assertThat(outcome(PRODUCT to 1, OTHER_PRODUCT to 1)).isEqualTo(SOLD_OUT)
            assertThat(outcome(PRODUCT to 1, THIRD_PRODUCT to 1)).isEqualTo(BUSY)
        }
        whilePermitsFull(OTHER_PRODUCT) {
            assertThat(outcome(PRODUCT to 1, OTHER_PRODUCT to 1)).isEqualTo(SOLD_OUT)
        }

        assertThat(bucketStocks(PRODUCT)).containsOnly(5)
        assertThat(reservationCount()).isZero()
    }

    @Test
    fun 마지막_재고를_자기_요청_키로_이미_예약했으면_재고_부족이_아니라_그_예약을_돌려준다() {
        seed(PRODUCT, listOf(1, 0, 0, 0, 0, 0, 0, 0))
        val key = newKey()
        val reserved = commandService.batchReserveStock(listOf(PRODUCT to 1), key)
        val before = counts()

        whilePermitsFull(PRODUCT) {
            assertThat(commandService.batchReserveStock(listOf(PRODUCT to 1), key)).isEqualTo(reserved)
        }

        assertThat(counts() - before).isEqualTo(Counts(queueFull = 1, soldOutAfterBusy = 0, insufficient = 0))
    }

    @Test
    fun 두_조회_사이에_자기_요청_키의_예약이_커밋돼도_재고_부족이라고_하지_않는다() {
        seed(PRODUCT, listOf(1, 0, 0, 0, 0, 0, 0, 0))
        val key = newKey()

        val answer = answerWithCommitBetweenReads(key, transactionManager)

        assertThat(reservationCount()).isEqualTo(1)
        assertThat(answer.exceptionOrNull()).isInstanceOf(InventoryBusyException::class.java)
    }

    @Test
    fun 격리_수준이_READ_COMMITTED여도_두_조회_사이에_커밋된_자기_예약을_놓치지_않는다() {
        seed(PRODUCT, listOf(1, 0, 0, 0, 0, 0, 0, 0))
        val key = newKey()

        val answer = answerWithCommitBetweenReads(key, readCommitted())

        assertThat(answer.getOrThrow().getValue(PRODUCT)).isEqualTo(reservationRepository.findByRequestKey(key).single().reservationId)
    }

    private fun expire(reservationId: String) {
        jdbcTemplate.update(
            "UPDATE inventory_reservations SET expires_at = ? WHERE reservation_id = ?", LocalDateTime.now().minusMinutes(1), reservationId
        )
        val result = ReservationLinkCheckJob(
            reservationRepository, bucketStockService,
            object : ReservationLinkPort {
                override fun check(reservationIds: List<String>) = ReservationLinkPort.LinkResult(emptyList(), reservationIds)
            },
            transactionManager, SimpleMeterRegistry(), 500, 2_500, 600, 24
        ).runCycle(LocalDateTime.now())
        assertThat(result.failed).isFalse()
    }

    private fun answerWithCommitBetweenReads(key: String, transactions: PlatformTransactionManager): Result<Map<Long, String>> {
        val firstAttempt = CommitOnce { commandService.batchReserveStock(listOf(PRODUCT to 1), key) }
        val buckets = object : InventoryBucketRepository by bucketRepository {
            override fun sumStockOfCompleteBuckets(productIds: List<Long>, bucketNos: List<Int>, bucketCount: Long): List<Array<Any>> =
                bucketRepository.sumStockOfCompleteBuckets(productIds, bucketNos, bucketCount).also { firstAttempt.run() }
        }
        val reservations = object : InventoryReservationRepository by reservationRepository {
            override fun findByRequestKey(requestKey: String): List<InventoryReservation> =
                reservationRepository.findByRequestKey(requestKey).also { firstAttempt.run() }
        }
        val fullGate = InventoryReservationGate(SimpleMeterRegistry(), 8, 1)
        val otherInstance = InventoryRequestKeyReservation(
            reservations,
            fullGate,
            reservationAttempt,
            BucketStockService(buckets, bucketLocker, SimpleMeterRegistry(), "bucket", 8),
            SimpleMeterRegistry(),
            transactions
        )
        return fullGate.withPermits(listOf(PRODUCT)) { runCatching { otherInstance.reserve(listOf(PRODUCT to 1), key) } }
    }

    private class CommitOnce(private val action: () -> Unit) {
        private var done = false

        fun run() {
            if (done) return
            done = true
            action()
        }
    }

    private fun readCommitted(): PlatformTransactionManager =
        object : PlatformTransactionManager by transactionManager {
            override fun getTransaction(definition: TransactionDefinition?): TransactionStatus =
                transactionManager.getTransaction(
                    DefaultTransactionDefinition().apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }
                )
        }

    private fun outcome(vararg items: Pair<Long, Int>, key: String = newKey()): String =
        try {
            commandService.batchReserveStock(items.toList(), key)
            RESERVED
        } catch (e: InventoryInsufficientStockException) {
            SOLD_OUT
        } catch (e: InventoryBusyException) {
            BUSY
        }

    private fun <T> whilePermitsFull(vararg productIds: Long, block: () -> T): T = fillPermits(productIds.toList(), PERMITS, block)

    private fun <T> fillPermits(productIds: List<Long>, remaining: Int, block: () -> T): T =
        if (remaining == 0) block() else reservationGate.withPermits(productIds) { fillPermits(productIds, remaining - 1, block) }

    private fun holdPermitsWithReserves(productId: Long): List<Future<String>> {
        val pending = List(PERMITS) { executor.submit<String> { outcome(productId to 1) } }
        val deadline = System.currentTimeMillis() + LOCK_WAIT_LIMIT_MS
        while (lockWaitCount("inventory_buckets") < PERMITS) {
            if (pending.any { it.isDone } || System.currentTimeMillis() > deadline) {
                throw AssertionError("허가를 쥔 예약 ${PERMITS}건의 잠금 대기가 보이지 않았다: done=${pending.map { it.isDone }}")
            }
            Thread.onSpinWait()
        }
        return pending
    }

    private fun simultaneously(count: Int, action: () -> String): List<String> {
        val start = CyclicBarrier(count)
        return List(count) {
            executor.submit<String> {
                start.await(30, TimeUnit.SECONDS)
                action()
            }
        }.map { it.get(60, TimeUnit.SECONDS) }
    }

    private fun <T> whileBucketsLocked(productId: Long, block: () -> T): T =
        withConnectionOutsidePool { holder ->
            holder.prepareStatement("SELECT stock_quantity FROM inventory_buckets WHERE product_id = ? AND bucket_no = ? FOR UPDATE").use {
                (0 until 8).forEach { bucketNo ->
                    it.setLong(1, productId)
                    it.setInt(2, bucketNo)
                    it.executeQuery().use { rows -> assertThat(rows.next()).isTrue() }
                }
            }
            block()
        }

    private fun addStock(connection: Connection, productId: Long, delta: Int) {
        connection.prepareStatement("UPDATE inventory_buckets SET stock_quantity = stock_quantity + ? WHERE product_id = ? AND bucket_no = 0").use {
            it.setInt(1, delta)
            it.setLong(2, productId)
            assertThat(it.executeUpdate()).isEqualTo(1)
        }
    }

    private fun seed(productId: Long, buckets: List<Int>) {
        buckets.forEachIndexed { bucketNo, stock ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)", productId, bucketNo, stock
            )
        }
    }

    private fun bucketStocks(productId: Long): List<Int> =
        jdbcTemplate.queryForList("SELECT stock_quantity FROM inventory_buckets WHERE product_id = ?", Int::class.java, productId)

    private fun reservationCount(): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM inventory_reservations", Int::class.java)!!

    private fun newKey(): String = UUID.randomUUID().toString()

    private fun counts() = Counts(
        queueFull = count("inventory.reserve.rejected", "queue_full"),
        soldOutAfterBusy = count("inventory.reserve.sold_out", "busy"),
        insufficient = count("inventory.reserve.rejected", "insufficient")
    )

    private fun count(name: String, reason: String): Int =
        meterRegistry.find(name).tag("reason", reason).counter()?.count()?.toInt() ?: 0

    private data class Counts(val queueFull: Int, val soldOutAfterBusy: Int, val insufficient: Int) {
        operator fun minus(other: Counts) =
            Counts(queueFull - other.queueFull, soldOutAfterBusy - other.soldOutAfterBusy, insufficient - other.insufficient)
    }

    companion object {
        private const val PRODUCT = 14_351L
        private const val OTHER_PRODUCT = 14_352L
        private const val THIRD_PRODUCT = 14_353L
        private const val PERMITS = 2
        private const val BURST = 20
        private const val LOCK_WAIT_LIMIT_MS = 15_000L
        private const val RESERVED = "예약됨"
        private const val SOLD_OUT = "재고 부족"
        private const val BUSY = "혼잡"
    }
}
