package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.hoppingmall.product.support.reserveStock
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("다른 처리와 겹친 예약 확정 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=64"])
class ConcurrentReservationConfirmMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var inventoryCommandService: InventoryCommandService

    @Autowired
    private lateinit var inventoryRepository: InventoryRepository

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @Test
    fun 먼저_온_확정이_커밋되기를_기다린_확정도_true를_답한다() {
        val reservationId = reserve(PRODUCT_ID)

        val second = confirmWhileFirstConfirmHolds(first = listOf(reservationId), second = listOf(reservationId))

        assertThat(second).isTrue()
        assertThat(status(reservationId)).isEqualTo("CONFIRMED")
        assertThat(stock(PRODUCT_ID)).isEqualTo(TOTAL - QUANTITY)
    }

    @Test
    fun 먼저_온_확정이_일부만_확정했으면_나머지를_확정하고_true를_답한다() {
        val shared = reserve(PRODUCT_ID)
        val remaining = reserve(OTHER_PRODUCT_ID)

        val second = confirmWhileFirstConfirmHolds(first = listOf(shared), second = listOf(shared, remaining))

        assertThat(second).isTrue()
        assertThat(status(shared)).isEqualTo("CONFIRMED")
        assertThat(status(remaining)).isEqualTo("CONFIRMED")
    }

    @Test
    fun 먼저_온_확정이_되돌려지면_기다리던_확정이_확정한다() {
        val reservationId = reserve(PRODUCT_ID)

        val second = confirmWhileFirstConfirmHolds(first = listOf(reservationId), second = listOf(reservationId), rollback = true)

        assertThat(second).isTrue()
        assertThat(status(reservationId)).isEqualTo("CONFIRMED")
    }

    @ParameterizedTest
    @ValueSource(strings = ["CANCELLED", "EXPIRED"])
    fun 기다리는_동안_예약이_취소되거나_만료되면_false를_답하고_함께_온_예약도_확정하지_않는다(finished: String) {
        val alive = reserve(PRODUCT_ID)
        val released = reserve(OTHER_PRODUCT_ID)

        val confirmed = confirmWhileStatusChanges(released, finished, listOf(alive, released))

        assertThat(confirmed).isFalse()
        assertThat(status(alive)).isEqualTo("RESERVED")
        assertThat(status(released)).isEqualTo(finished)
    }

    @Test
    fun 이미_확정된_예약이_기다리는_동안_취소되면_false를_답한다() {
        val reservationId = reserve(PRODUCT_ID)
        assertThat(confirm(listOf(reservationId))).isTrue()

        val confirmed = confirmWhileStatusChanges(reservationId, "CANCELLED", listOf(reservationId))

        assertThat(confirmed).isFalse()
        assertThat(status(reservationId)).isEqualTo("CANCELLED")
    }

    @Test
    fun 확정_둘과_취소가_순서를_뒤집어_동시에_와도_교착_없이_두_확정의_답이_남은_상태와_같다() {
        seedStock(PRODUCT_ID)
        seedStock(OTHER_PRODUCT_ID)
        val deadlocksBefore = deadlocks()

        repeat(RACE_ROUNDS) {
            val ids = listOf(PRODUCT_ID, OTHER_PRODUCT_ID).map { inventoryCommandService.reserveStock(it, 1) }
            val barrier = CyclicBarrier(3)
            val confirms = listOf(ids, ids.reversed()).map { requested ->
                executor.submit(Callable { barrier.await(10, TimeUnit.SECONDS); confirm(requested) })
            }
            val cancel = executor.submit {
                barrier.await(10, TimeUnit.SECONDS)
                inventoryCommandService.cancelReservations(ids.reversed())
            }

            val answers = confirms.map { it.get(30, TimeUnit.SECONDS) }
            cancel.get(30, TimeUnit.SECONDS)

            val statuses = ids.map(::status)
            assertThat(statuses).isIn(listOf("CONFIRMED", "CONFIRMED"), listOf("CANCELLED", "CANCELLED"))
            assertThat(answers).containsOnly(statuses.first() == "CONFIRMED")
            inventoryCommandService.cancelConfirmedReservations(ids)
        }

        assertThat(deadlocks()).isEqualTo(deadlocksBefore)
        assertThat(stock(PRODUCT_ID)).isEqualTo(TOTAL)
        assertThat(stock(OTHER_PRODUCT_ID)).isEqualTo(TOTAL)
    }

    @Test
    fun 확정은_예약_행만_잠그고_버킷은_잠그지_않는다() {
        val confirmed = reserve(PRODUCT_ID)
        val reserved = reserve(OTHER_PRODUCT_ID)
        assertThat(confirm(listOf(confirmed))).isTrue()

        val lockedTables = transactionTemplate.execute {
            assertThat(confirm(listOf(reserved, confirmed))).isTrue()
            jdbcTemplate.queryForList(
                "SELECT DISTINCT OBJECT_NAME FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = DATABASE()",
                String::class.java
            )
        }

        assertThat(lockedTables).containsExactly("inventory_reservations")
    }

    private fun confirm(reservationIds: List<String>): Boolean =
        try {
            inventoryCommandService.confirmReservations(reservationIds)
        } catch (e: ReservationConfirmFailedException) {
            false
        }

    private fun confirmWhileFirstConfirmHolds(first: List<String>, second: List<String>, rollback: Boolean = false): Boolean {
        var answer: Boolean? = null
        val pending = transactionTemplate.execute { transaction ->
            assertThat(confirm(first)).isTrue()
            val enteredAt = AtomicLong(0L)
            val future = executor.submit<Result<Unit>> {
                enteredAt.set(System.currentTimeMillis())
                runCatching { answer = confirm(second) }
            }
            awaitLockWait(future, enteredAt, "두 번째 확정", "inventory_reservations")
            if (rollback) transaction.setRollbackOnly()
            future
        }!!
        pending.get(30, TimeUnit.SECONDS).getOrThrow()
        return answer!!
    }

    private fun confirmWhileStatusChanges(reservationId: String, status: String, requested: List<String>): Boolean {
        var answer: Boolean? = null
        runWhileHolding(
            holdingChanges = { holder ->
                holder.prepareStatement("UPDATE inventory_reservations SET status = ? WHERE reservation_id = ?").use {
                    it.setString(1, status)
                    it.setString(2, reservationId)
                    assertThat(it.executeUpdate()).isEqualTo(1)
                }
            },
            actionName = "확정",
            waitTable = "inventory_reservations"
        ) { answer = confirm(requested) }.getOrThrow()
        return answer!!
    }

    private fun reserve(productId: Long): String {
        seedStock(productId)
        return inventoryCommandService.reserveStock(productId, QUANTITY)
    }

    private fun seedStock(productId: Long) {
        inventoryRepository.saveAndFlush(Inventory.create(productId = productId, stockQuantity = TOTAL))
        (0 until BUCKETS).forEach { bucketNo ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
                productId, bucketNo, TOTAL / BUCKETS
            )
        }
    }

    private fun status(reservationId: String): String =
        jdbcTemplate.queryForObject("SELECT status FROM inventory_reservations WHERE reservation_id = ?", String::class.java, reservationId)!!

    private fun stock(productId: Long): Int =
        jdbcTemplate.queryForObject("SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, productId)!!

    private fun deadlocks(): Long =
        jdbcTemplate.queryForObject("SELECT `COUNT` FROM information_schema.INNODB_METRICS WHERE NAME = 'lock_deadlocks'", Long::class.java)!!

    companion object {
        private const val PRODUCT_ID = 12_101L
        private const val OTHER_PRODUCT_ID = 12_102L
        private const val BUCKETS = 8
        private const val TOTAL = 80
        private const val QUANTITY = 3
        private const val RACE_ROUNDS = 50
    }
}
