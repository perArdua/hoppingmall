package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("예약 번호로 잠그는 문장의 잠금 범위 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ReservationRowLockRangeMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var inventoryCommandService: InventoryCommandService

    @Autowired
    private lateinit var inventoryReservationRepository: InventoryReservationRepository

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @BeforeEach
    fun seedFinishedReservations() {
        jdbcTemplate.execute("TRUNCATE TABLE inventory_reservations")
        insertReservations(FINISHED_ROWS, "ELT(1 + n % 2, 'CANCELLED', 'EXPIRED')", "NOW(6) - INTERVAL 3 DAY - INTERVAL n SECOND")
    }

    @Test
    fun 확정된_예약의_재확정은_상태_인덱스가_더_싸_보여도_요청한_예약_행만_잠근다() {
        val targets = insertTargets("CONFIRMED")
        assertStatusIndexPreferred("batchConfirmByCas", targets.ids)

        assertLocksOnlyTargets(targets.ids) {
            assertThat(inventoryCommandService.confirmReservations(targets.reservationIds)).isTrue()
        }
    }

    @Test
    fun 취소할_예약을_잠글_때_상태_인덱스가_더_싸_보여도_요청한_예약_행만_잠근다() {
        val targets = insertTargets("CONFIRMED")
        assertStatusIndexPreferred("lockCancellable", targets.ids)

        assertLocksOnlyTargets(targets.ids) {
            assertThat(inventoryReservationRepository.lockCancellable(targets.ids)).isEmpty()
        }
    }

    @Test
    fun 확정된_예약을_잠글_때_상태_인덱스가_더_싸_보여도_요청한_예약_행만_잠근다() {
        val targets = insertTargets("CANCELLED")
        assertStatusIndexPreferred("lockConfirmed", targets.ids)

        assertLocksOnlyTargets(targets.ids) {
            assertThat(inventoryReservationRepository.lockConfirmed(targets.ids)).isEmpty()
        }
    }

    @Test
    fun 확정된_예약의_취소가_도는_동안_온_재확정은_교착_없이_기다렸다가_거절된다() {
        val targets = insertTargets("CONFIRMED")
        assertStatusIndexPreferred("batchConfirmByCas", targets.ids)

        val reconfirm = transactionTemplate.execute {
            assertThat(inventoryReservationRepository.lockConfirmed(targets.ids)).hasSize(TARGET_ROWS)
            val enteredAt = AtomicLong(0L)
            val pending = executor.submit<Result<Unit>> {
                enteredAt.set(System.currentTimeMillis())
                runCatching<Unit> { inventoryCommandService.confirmReservations(targets.reservationIds) }
            }
            awaitLockWait(pending, enteredAt, "재확정", "inventory_reservations")
            assertThat(inventoryReservationRepository.cancelByIds(targets.ids, LocalDateTime.now())).isEqualTo(TARGET_ROWS)
            pending
        }!!.get(30, TimeUnit.SECONDS)

        assertThat(reconfirm.exceptionOrNull()).isInstanceOf(ReservationConfirmFailedException::class.java)
        assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT status FROM inventory_reservations WHERE id >= ? AND id <= ?",
                String::class.java, targets.ids.min(), targets.ids.max()
            )
        ).containsExactly("CANCELLED")
    }

    @Test
    fun 확정_갱신은_영속성_컨텍스트의_변경을_먼저_반영하고_갱신한_값을_다시_읽게_한다() {
        val targets = insertTargets("CANCELLED")
        val confirmedAt = LocalDateTime.of(2026, 12, 27, 10, 20, 30, 123_456_000)

        transactionTemplate.executeWithoutResult {
            val pending = inventoryReservationRepository.findById(targets.ids.first()).get()
            pending.status = ReservationStatus.CLAIMED

            val updated = inventoryReservationRepository.batchConfirmByCas(targets.ids, listOf("RESERVED", "CLAIMED"), confirmedAt)

            assertThat(updated).isEqualTo(1)
            val reloaded = inventoryReservationRepository.findById(targets.ids.first()).get()
            assertThat(reloaded.status).isEqualTo(ReservationStatus.CONFIRMED)
            assertThat(reloaded.updatedAt).isEqualTo(confirmedAt)
        }

        assertThat(inventoryReservationRepository.findAllById(targets.ids).map { it.status })
            .containsExactlyInAnyOrderElementsOf(List(TARGET_ROWS - 1) { ReservationStatus.CANCELLED } + ReservationStatus.CONFIRMED)
    }

    private fun assertLocksOnlyTargets(ids: List<Long>, action: () -> Unit) {
        val locks = transactionTemplate.execute {
            action()
            jdbcTemplate.queryForList(
                """
                SELECT INDEX_NAME, LOCK_MODE, LOCK_DATA FROM performance_schema.data_locks
                WHERE OBJECT_SCHEMA = DATABASE() AND LOCK_TYPE = 'RECORD'
                """.trimIndent()
            )
        }!!
        assertThat(locks.map { listOf(it["INDEX_NAME"], it["LOCK_MODE"], it["LOCK_DATA"]) })
            .containsExactlyInAnyOrderElementsOf(ids.map { listOf("PRIMARY", "X,REC_NOT_GAP", it.toString()) })
    }

    private fun assertStatusIndexPreferred(methodName: String, ids: List<Long>) {
        val unhinted = InventoryReservationRepository::class.java.methods
            .single { it.name == methodName }
            .getAnnotation(Query::class.java)
            .value
            .replace("FORCE INDEX (PRIMARY)", "")
            .replace(":ids", ids.joinToString(","))
            .replace(":expectedStatuses", "'RESERVED', 'CLAIMED'")
            .replace(":updatedAt", "NOW(6)")
        val plan = jdbcTemplate.queryForList("EXPLAIN $unhinted")
        assertThat(plan.map { it["key"].toString() })
            .withFailMessage { "인덱스를 지정하지 않으면 상태 인덱스를 고르는 상황이어야 이 시험이 뜻이 있다: $plan" }
            .allMatch { it.startsWith("idx_reservation_status") }
    }

    private fun insertTargets(status: String): Targets {
        val lastId = maxId()
        insertReservations(TARGET_ROWS, "'$status'", "NOW(6) + INTERVAL n SECOND")
        jdbcTemplate.queryForList("ANALYZE TABLE inventory_reservations")
        val rows = jdbcTemplate.queryForList("SELECT id, reservation_id FROM inventory_reservations WHERE id > ? ORDER BY id", lastId)
        assertThat(rows).hasSize(TARGET_ROWS)
        return Targets(rows.map { (it["id"] as Number).toLong() }, rows.map { it["reservation_id"].toString() })
    }

    private fun maxId(): Long = jdbcTemplate.queryForObject("SELECT MAX(id) FROM inventory_reservations", Long::class.java)!!

    private fun insertReservations(count: Int, status: String, at: String) {
        jdbcTemplate.update(
            """
            INSERT INTO inventory_reservations (reservation_id, product_id, quantity, status, expires_at, created_at, updated_at)
            SELECT UUID(), $PRODUCT_BASE + n % 50, 1, $status, $at, $at, $at
            FROM (
                SELECT ones.d + tens.d * 10 + hundreds.d * 100 + thousands.d * 1000 AS n
                FROM $DIGITS ones CROSS JOIN $DIGITS tens CROSS JOIN $DIGITS hundreds CROSS JOIN $DIGITS thousands
            ) numbers
            WHERE n < ?
            """.trimIndent(),
            count
        )
    }

    private data class Targets(val ids: List<Long>, val reservationIds: List<String>)

    companion object {
        private const val FINISHED_ROWS = 6_000
        private const val TARGET_ROWS = 10
        private const val PRODUCT_BASE = 75_700L
        private val DIGITS = (0..9).joinToString(" UNION ALL ", "(", ")") { "SELECT $it AS d" }
    }
}
