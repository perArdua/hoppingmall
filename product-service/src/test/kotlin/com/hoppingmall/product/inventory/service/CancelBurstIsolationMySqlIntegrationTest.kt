package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.grpc.GrpcProductQueryService
import com.hoppingmall.product.grpc.ProductIdRequest
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.HikariPoolMXBean
import com.hoppingmall.product.support.cancelReservation
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("한 상품의 취소가 몰릴 때 예약과 조회가 막히지 않는지 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(
    properties = [
        "inventory.mode=bucket", "inventory.bucket.count=8",
        "inventory.cancel.permits=2", "inventory.cancel.wait-ms=60000", "inventory.cancel.max-waiting=62"
    ]
)
class CancelBurstIsolationMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var commandService: InventoryCommandService

    @Autowired
    private lateinit var productQueryService: GrpcProductQueryService

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    private val pool: HikariPoolMXBean get() = dataSource.unwrap(HikariDataSource::class.java).hikariPoolMXBean

    @BeforeEach
    fun seedProducts() {
        jdbcTemplate.update("DELETE FROM products")
        listOf(CANCELLED_PRODUCT, OTHER_PRODUCT).forEach { productId ->
            jdbcTemplate.update(
                "INSERT INTO products (id, seller_id, category_id, name, description, price, status, withdrawal_restricted, created_at, updated_at) " +
                    "VALUES (?, 1, 1, 'p', 'd', 100, 'AVAILABLE', false, NOW(), NOW())",
                productId
            )
            jdbcTemplate.update(
                "INSERT INTO inventories (product_id, stock_quantity, created_at, updated_at) VALUES (?, ?, NOW(), NOW())",
                productId, BUCKETS * STOCK_PER_BUCKET
            )
            repeat(BUCKETS) { bucketNo ->
                jdbcTemplate.update(
                    "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)", productId, bucketNo, STOCK_PER_BUCKET
                )
            }
        }
    }

    @Test
    fun 취소_예순네_건이_예약_행을_기다리며_밀려도_예약과_상품_조회가_끝나고_한도를_넘은_취소는_다시_보내면_한_번만_복원된다() {
        val reservationIds = List(CANCELS) { reserve(CANCELLED_PRODUCT) }
        val refused = reserve(CANCELLED_PRODUCT)
        val waitedBefore = waitedCancels()

        withConnectionOutsidePool { holder ->
            lockReservations(holder, reservationIds)
            val cancels = reservationIds.map { inBackground { commandService.cancelReservations(listOf(it)) } }
            awaitPiledUp(waitedBefore)

            assertReservationsAndQueriesFinish()
            assertThat(cancels).noneMatch { it.isDone }
            inBackground {
                assertThatThrownBy { commandService.cancelReservations(listOf(refused)) }.isInstanceOf(InventoryBusyException::class.java)
            }.finish()
            assertThat(statusOf(refused)).isEqualTo("RESERVED")
            assertThat(totalOf(CANCELLED_PRODUCT)).isEqualTo(BUCKETS * STOCK_PER_BUCKET - CANCELS - 1 - 1)

            holder.rollback()
            cancels.forEach { it.finish() }
        }

        assertThat(totalOf(CANCELLED_PRODUCT)).isEqualTo(BUCKETS * STOCK_PER_BUCKET - 1 - 1)
        repeat(2) { commandService.cancelReservations(listOf(refused)) }
        assertThat(statusOf(refused)).isEqualTo("CANCELLED")
        assertThat(totalOf(CANCELLED_PRODUCT)).isEqualTo(BUCKETS * STOCK_PER_BUCKET - 1)
    }

    @Test
    fun 버킷_하나가_잠겨_있어도_취소_예순네_건이_모두_끝나고_예약과_상품_조회도_끝난다() {
        val reservationIds = List(CANCELS) { reserve(CANCELLED_PRODUCT) }

        withConnectionOutsidePool { holder ->
            holder.prepareStatement(
                "SELECT stock_quantity FROM inventory_buckets WHERE product_id = $CANCELLED_PRODUCT AND bucket_no = 3 FOR UPDATE"
            ).use { assertThat(it.executeQuery().next()).isTrue() }
            val cancels = reservationIds.map { inBackground { commandService.cancelReservations(listOf(it)) } }

            assertReservationsAndQueriesFinish()
            cancels.forEach { it.finish() }
        }

        assertThat(totalOf(CANCELLED_PRODUCT)).isEqualTo(BUCKETS * STOCK_PER_BUCKET - 1)
    }

    @Test
    fun 자리를_기다리는_취소는_세_가지_취소_모두_연결을_쥐지_않는다() {
        val reservationIds = List(5) { reserve(CANCELLED_PRODUCT) }
        val waitedBefore = waitedCancels()

        withConnectionOutsidePool { holder ->
            lockReservations(holder, reservationIds)
            val running = reservationIds.take(2).map { inBackground { commandService.cancelReservations(listOf(it)) } }
            await("취소 두 건이 예약 행을 기다리는") { lockWaitCountOutsidePool(holder) == 2L }
            val waiting = listOf(
                inBackground { commandService.cancelReservation(reservationIds[2]) },
                inBackground { commandService.cancelReservations(listOf(reservationIds[3])) },
                inBackground { commandService.cancelConfirmedReservations(listOf(reservationIds[4])) }
            )
            await("취소 세 건이 자리를 기다리는") { waitedCancels() - waitedBefore == 3.0 }

            await("실행 중인 취소 두 건만 연결을 쥔") { pool.activeConnections == 2 && pool.threadsAwaitingConnection == 0 }
            assertThat(waiting).noneMatch { it.isDone }

            holder.rollback()
            (running + waiting).forEach { it.finish() }
        }
    }

    private fun assertReservationsAndQueriesFinish() {
        listOf(OTHER_PRODUCT, CANCELLED_PRODUCT).forEach { productId ->
            inBackground { reserve(productId) }.finish()
            val found = inBackground {
                runBlocking { productQueryService.findProductById(ProductIdRequest.newBuilder().setProductId(productId).build()) }
            }.finish()
            assertThat(found.id).isEqualTo(productId)
        }
    }

    private fun reserve(productId: Long): String =
        commandService.batchReserveStock(listOf(productId to 1), UUID.randomUUID().toString()).getValue(productId)

    private fun lockReservations(connection: Connection, reservationIds: List<String>) {
        val ids = reservationIds.map {
            jdbcTemplate.queryForObject("SELECT id FROM inventory_reservations WHERE reservation_id = ?", Long::class.java, it)!!
        }
        connection.prepareStatement("SELECT id FROM inventory_reservations WHERE id = ? FOR UPDATE").use { statement ->
            ids.forEach { id ->
                statement.setLong(1, id)
                assertThat(statement.executeQuery().next()).isTrue()
            }
        }
    }

    private fun awaitPiledUp(waitedBefore: Double) = await("취소가 밀린") {
        waitedCancels() - waitedBefore == CANCELS - 2.0 || pool.threadsAwaitingConnection > CANCELS / 2
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("$what 상태가 되지 않았다: active=${pool.activeConnections}, pending=${pool.threadsAwaitingConnection}, waited=${waitedCancels()}")
            }
            Thread.sleep(5)
        }
    }

    private fun lockWaitCountOutsidePool(connection: Connection): Long =
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT COUNT(*) FROM performance_schema.data_locks " +
                    "WHERE OBJECT_SCHEMA = DATABASE() AND OBJECT_NAME = 'inventory_reservations' AND LOCK_STATUS = 'WAITING'"
            ).use { it.next(); it.getLong(1) }
        }

    private fun <T> inBackground(action: () -> T): Future<T> = executor.submit<T> { action() }

    private fun <T> Future<T>.finish(): T = get(15, TimeUnit.SECONDS)

    private fun waitedCancels() = meterRegistry.counter("inventory.cancel.wait").count()

    private fun statusOf(reservationId: String): String =
        jdbcTemplate.queryForObject("SELECT status FROM inventory_reservations WHERE reservation_id = ?", String::class.java, reservationId)!!

    private fun totalOf(productId: Long): Int =
        jdbcTemplate.queryForObject("SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, productId)!!

    companion object {
        private const val CANCELLED_PRODUCT = 91_502L
        private const val OTHER_PRODUCT = 91_503L
        private const val CANCELS = 64
        private const val BUCKETS = 8
        private const val STOCK_PER_BUCKET = 100
    }
}
