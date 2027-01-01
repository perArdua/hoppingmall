package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID

@DisplayName("결제를 기다리는 재고 읽기의 읽는 범위 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(
    properties = ["inventory.bucket.count=8", "inventory.held.max-counted=100", "inventory.held.max-staleness-ms=60000"]
)
class HeldStockReadRangeMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var heldStockReader: HeldStockReader

    @Test
    fun 다른_상품의_결제_대기_예약이_상한을_넘어_쌓여도_품절_안내가_읽는_행은_늘지_않는다() {
        listOf(FEW, MANY).forEach { seed(it, stock = 0, held = 1) }
        reserveOthers(2 * MAX_COUNTED)
        val few = reading { heldStockReader.shortOf(listOf(FEW to 1)) }

        reserveOthers(20_000)
        val many = reading { heldStockReader.shortOf(listOf(MANY to 1)) }

        assertThat(many.rowsExamined)
            .withFailMessage { "품절 안내가 읽은 행: 다른 상품 예약 ${2 * MAX_COUNTED}건일 때 ${few.rowsExamined}개, 20000건을 더한 뒤 ${many.rowsExamined}개" }
            .isEqualTo(few.rowsExamined)
            .isBetween(1L, 3L * MAX_COUNTED)
        assertThat(many.result.single().mayReturn).isTrue()
    }

    @Test
    fun 결제_대기_예약이_상한과_같으면_시각을_알리고_하나라도_넘으면_시각_없이_돌아올_수_있다고만_한다() {
        listOf(AT_LIMIT, OVER_LIMIT).forEach { seed(it, stock = 0, held = 1) }
        reserveOthers(MAX_COUNTED - 2)
        val atLimit = heldStockReader.shortOf(listOf(AT_LIMIT to 1)).single()

        reserveOthers(1)
        val overLimit = heldStockReader.shortOf(listOf(OVER_LIMIT to 1)).single()

        assertThat(atLimit.mayReturn to atLimit.heldQuantity).isEqualTo(true to 1L)
        assertThat(atLimit.heldUntil).isAfter(LocalDateTime.now().plusSeconds(1_000))
        assertThat(overLimit).isEqualTo(HeldStockReader.ShortStock(OVER_LIMIT, 1, true, null))
    }

    @Test
    fun 품절_상품을_기억하는_동안_재고가_있는_상품을_함께_주문해도_전체_예약을_다시_세지_않는다() {
        seed(SOLD_OUT, stock = 0, held = 1)
        seed(IN_STOCK, stock = 1, held = 1)
        val order = listOf(SOLD_OUT to 1, IN_STOCK to 1)

        val first = reading { heldStockReader.shortOf(order) }
        val second = reading { heldStockReader.shortOf(order) }

        assertThat(first.result.map { it.productId }).containsExactly(SOLD_OUT)
        assertThat(second.result).isEqualTo(first.result)
        assertThat(first.counts to second.counts).isEqualTo(1L to 0L)
    }

    private fun seed(productId: Long, stock: Int, held: Int) {
        val buckets = (0 until BUCKETS).joinToString(",") { "($productId, $it, $stock)" }
        jdbcTemplate.update("INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES $buckets")
        reserve(List(held) { productId })
    }

    private fun reserveOthers(count: Int) {
        reserve(List(count) { OTHERS + it % 500 })
        jdbcTemplate.queryForList("ANALYZE TABLE inventory_reservations")
    }

    private fun reserve(productIds: List<Long>) {
        val now = LocalDateTime.now()
        val rows = productIds.mapIndexed { index, productId ->
            arrayOf<Any>(UUID.randomUUID().toString(), productId, STATUSES[index % 2], Timestamp.valueOf(now.plusHours(1)), Timestamp.valueOf(now), Timestamp.valueOf(now))
        }
        rows.chunked(INSERT_CHUNK).forEach { chunk ->
            jdbcTemplate.update(
                "INSERT INTO inventory_reservations (reservation_id, product_id, quantity, status, expires_at, created_at, updated_at) VALUES " +
                    chunk.joinToString(",") { "(?, ?, 1, ?, ?, ?, ?)" },
                *chunk.flatMap { it.toList() }.toTypedArray()
            )
        }
    }

    private fun <T> reading(read: () -> T): Reading<T> {
        val (countsBefore, rowsBefore) = statements()
        val result = read()
        val (counts, rows) = statements()
        return Reading(result, counts - countsBefore, rows - rowsBefore)
    }

    private fun statements(): Pair<Long, Long> =
        jdbcTemplate.queryForObject(
            """
            SELECT COALESCE(SUM(IF(DIGEST_TEXT LIKE '%COUNT (%', COUNT_STAR, 0)), 0), COALESCE(SUM(SUM_ROWS_EXAMINED), 0)
            FROM performance_schema.events_statements_summary_by_digest
            WHERE SCHEMA_NAME = DATABASE() AND DIGEST_TEXT LIKE 'SELECT%inventory_reservations%' AND DIGEST_TEXT NOT LIKE '%expires_at%'
            """.trimIndent()
        ) { row, _ -> row.getLong(1) to row.getLong(2) }!!

    private data class Reading<T>(val result: T, val counts: Long, val rowsExamined: Long)

    private companion object {
        const val BUCKETS = 8
        const val MAX_COUNTED = 100
        const val INSERT_CHUNK = 2_000
        const val FEW = 77_001L
        const val MANY = 77_002L
        const val AT_LIMIT = 77_003L
        const val OVER_LIMIT = 77_004L
        const val SOLD_OUT = 77_005L
        const val IN_STOCK = 77_006L
        const val OTHERS = 78_000L
        val STATUSES = listOf("RESERVED", "CLAIMED")
    }
}
