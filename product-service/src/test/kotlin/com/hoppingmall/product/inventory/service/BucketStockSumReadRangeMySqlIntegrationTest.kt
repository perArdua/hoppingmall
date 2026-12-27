package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate

@DisplayName("버킷 합 조회의 읽는 범위 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=64"])
class BucketStockSumReadRangeMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var bucketStockService: BucketStockService

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @BeforeEach
    fun seedBuckets() {
        (0 until PRODUCTS).chunked(INSERT_CHUNK).forEach { chunk ->
            val values = chunk.joinToString(",") { index ->
                (0 until BUCKETS).joinToString(",") { bucketNo -> "(${PRODUCT_BASE + index}, $bucketNo, $STOCK_PER_BUCKET)" }
            }
            jdbcTemplate.update("INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES $values")
        }
        jdbcTemplate.queryForList("ANALYZE TABLE inventory_buckets")
    }

    @Test
    fun 여러_상품의_버킷_합_조회는_버킷_표_전체를_읽지_않는다() {
        val productIds = listOf(PRODUCT_BASE + 3, PRODUCT_BASE + 250, PRODUCT_BASE + 499)

        val (totals, rowsExamined) = readingRows { bucketStockService.totalStocks(productIds) }

        assertThat(totals).isEqualTo(productIds.associateWith { BUCKETS * STOCK_PER_BUCKET })
        assertReadsOnlyRequestedBuckets(rowsExamined)
    }

    @Test
    fun 상품_하나의_버킷_합_조회는_버킷_표_전체를_읽지_않는다() {
        val (total, rowsExamined) = readingRows { bucketStockService.totalStock(PRODUCT_BASE + 250) }

        assertThat(total).isEqualTo(BUCKETS * STOCK_PER_BUCKET)
        assertReadsOnlyRequestedBuckets(rowsExamined)
    }

    @Test
    fun 허가를_못_얻은_예약의_재고_확인은_버킷_표_전체를_읽지_않고_버킷을_잠그지_않는다() {
        val items = listOf(PRODUCT_BASE + 3, PRODUCT_BASE + 250, PRODUCT_BASE + 499).map { it to BUCKETS * STOCK_PER_BUCKET + 1 }

        val (result, rowsExamined) = readingRows { bucketStockService.isSoldOut(items) to lockedBucketRows() }

        assertThat(result).isEqualTo(true to 0L)
        assertReadsOnlyRequestedBuckets(rowsExamined)
    }

    @Test
    fun 재고_복원은_버킷_표_전체를_읽지_않는다() {
        val (_, rowsExamined) = readingRows { bucketStockService.restore(PRODUCT_BASE + 250, 1) }

        assertReadsOnlyRequestedBuckets(rowsExamined)
    }

    private fun assertReadsOnlyRequestedBuckets(rowsExamined: Long) {
        assertThat(rowsExamined)
            .withFailMessage { "버킷 합 조회가 읽은 행 ${rowsExamined}개(버킷 표 ${PRODUCTS * BUCKETS}행, 한도 ${READ_LIMIT}행)" }
            .isBetween(1L, READ_LIMIT)
    }

    private fun lockedBucketRows(): Long =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = DATABASE() AND THREAD_ID = PS_CURRENT_THREAD_ID()",
            Long::class.java
        )!!

    private fun <T : Any> readingRows(read: () -> T): Pair<T, Long> =
        transactionTemplate.execute {
            val lastEventId = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(EVENT_ID), 0) FROM performance_schema.events_statements_history WHERE THREAD_ID = PS_CURRENT_THREAD_ID()",
                Long::class.java
            )!!
            val result = read()
            val rowsExamined = jdbcTemplate.queryForObject(
                """
                SELECT COALESCE(SUM(ROWS_EXAMINED), 0) FROM performance_schema.events_statements_history
                WHERE THREAD_ID = PS_CURRENT_THREAD_ID() AND EVENT_ID > ? AND SQL_TEXT LIKE '%inventory_buckets%'
                """.trimIndent(),
                Long::class.java,
                lastEventId
            )!!
            result to rowsExamined
        }!!

    companion object {
        private const val PRODUCTS = 500
        private const val BUCKETS = 8
        private const val STOCK_PER_BUCKET = 5
        private const val INSERT_CHUNK = 100
        private const val READ_LIMIT = 100L
        private const val PRODUCT_BASE = 76_500L
    }
}
