package com.hoppingmall.product.internal

import com.hoppingmall.product.grpc.GrpcInventoryCommandService
import com.hoppingmall.product.grpc.GrpcProductStatisticsCommandService
import com.hoppingmall.product.grpc.InventoryCommandServerPerClass
import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.product.domain.ProductStatistics
import com.hoppingmall.product.product.domain.repository.ProductStatisticsRepository
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicLong

abstract class RefundRequestKeyScenarios : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var grpcInventoryCommandService: GrpcInventoryCommandService

    @Autowired
    protected lateinit var inventoryRepository: InventoryRepository

    @Autowired
    private lateinit var productStatisticsRepository: ProductStatisticsRepository

    @Autowired
    private lateinit var grpcProductStatisticsCommandService: GrpcProductStatisticsCommandService

    private lateinit var caller: GrpcInventoryCommandCaller

    private lateinit var refundCaller: GrpcRefundStatisticsCaller

    private val refundId = REFUND_SEQUENCE.incrementAndGet()

    protected abstract fun seedInventory(productId: Long, stockQuantity: Int)

    protected abstract fun stock(productId: Long): Int

    @BeforeEach
    fun connect() {
        val running = server.serving(grpcInventoryCommandService, grpcProductStatisticsCommandService)
        caller = GrpcInventoryCommandCaller(running)
        refundCaller = GrpcRefundStatisticsCaller(running)
    }

    @BeforeEach
    fun cleanStatistics() {
        jdbcTemplate.update("DELETE FROM product_statistics WHERE product_id IN (?, ?)", PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 같은_요청_키로_재고_증가를_두_번_보내면_재고는_한_번만_늘고_둘_다_성공한다() {
        seedInventory(PRODUCT_A, 10)

        assertThat(caller.increase(PRODUCT_A, 3, inventoryKey(1))).isEqualTo(CallerAnswer.Done)
        assertThat(caller.increase(PRODUCT_A, 3, inventoryKey(1))).isEqualTo(CallerAnswer.Done)

        assertThat(stock(PRODUCT_A)).isEqualTo(13)
    }

    @Test
    fun 같은_요청_키로_환불_통계를_두_번_보내면_한_번만_더해지고_둘_다_성공한다() {
        seedStatistics(PRODUCT_A)

        assertThat(refundCaller.refund(PRODUCT_A, 2, "19999.99", requestKey = statisticsKey(1))).isEqualTo(CallerAnswer.Done)
        assertThat(refundCaller.refund(PRODUCT_A, 2, "19999.99", requestKey = statisticsKey(1))).isEqualTo(CallerAnswer.Done)

        assertThat(refundQuantity(PRODUCT_A)).isEqualTo(2L)
        assertThat(refundAmount(PRODUCT_A)).isEqualByComparingTo("19999.99")
    }

    @Test
    fun 같은_환불이라도_항목_키가_다르면_항목마다_재고와_통계를_반영한다() {
        seedInventory(PRODUCT_A, 10)
        seedInventory(PRODUCT_B, 10)
        seedStatistics(PRODUCT_A)
        seedStatistics(PRODUCT_B)

        assertThat(caller.increase(PRODUCT_A, 1, inventoryKey(1))).isEqualTo(CallerAnswer.Done)
        assertThat(caller.increase(PRODUCT_B, 2, inventoryKey(2))).isEqualTo(CallerAnswer.Done)
        assertThat(refundCaller.refund(PRODUCT_A, 1, "10000", requestKey = statisticsKey(1))).isEqualTo(CallerAnswer.Done)
        assertThat(refundCaller.refund(PRODUCT_B, 2, "30000", requestKey = statisticsKey(2))).isEqualTo(CallerAnswer.Done)

        assertThat(stock(PRODUCT_A)).isEqualTo(11)
        assertThat(stock(PRODUCT_B)).isEqualTo(12)
        assertThat(refundQuantity(PRODUCT_A)).isEqualTo(1L)
        assertThat(refundQuantity(PRODUCT_B)).isEqualTo(2L)
    }

    @Test
    fun 처리에_실패한_요청의_키는_남지_않아_같은_키로_다시_보내면_반영한다() {
        assertThat(caller.increase(PRODUCT_A, 3, inventoryKey(1))).isEqualTo(CallerAnswer.Refused("INV001"))
        seedInventory(PRODUCT_A, 10)

        assertThat(caller.increase(PRODUCT_A, 3, inventoryKey(1))).isEqualTo(CallerAnswer.Done)

        assertThat(stock(PRODUCT_A)).isEqualTo(13)
    }

    @Test
    fun 같은_요청_키를_다른_요청이_먼저_처리하고_있으면_그_요청이_끝난_뒤_재고를_바꾸지_않고_성공한다() {
        seedInventory(PRODUCT_A, 10)
        val key = inventoryKey(1)

        val result = runWhileHolding(
            holdingChanges = { connection ->
                connection.prepareStatement(
                    "INSERT INTO applied_request_keys (operation, request_key, created_at) VALUES ('INVENTORY_INCREASE', ?, NOW(6))"
                ).use {
                    it.setString(1, key)
                    it.executeUpdate()
                }
            },
            actionName = "같은 키의 재고 증가",
            waitTable = "applied_request_keys"
        ) {
            assertThat(caller.increase(PRODUCT_A, 3, key)).isEqualTo(CallerAnswer.Done)
        }

        assertThat(result.isSuccess).withFailMessage { result.exceptionOrNull().toString() }.isTrue()
        assertThat(stock(PRODUCT_A)).isEqualTo(10)
    }

    @Test
    fun 길이_한도를_넘는_요청_키는_거절하고_재고를_바꾸지_않는다() {
        seedInventory(PRODUCT_A, 10)

        assertThat(caller.increase(PRODUCT_A, 3, "k".repeat(65))).isEqualTo(CallerAnswer.Refused("IRK001"))

        assertThat(stock(PRODUCT_A)).isEqualTo(10)
    }

    private fun inventoryKey(orderItemId: Long) = "refund-$refundId-item-$orderItemId"

    private fun statisticsKey(orderItemId: Long) = "${inventoryKey(orderItemId)}-stat"

    private fun seedStatistics(productId: Long) {
        productStatisticsRepository.saveAndFlush(
            ProductStatistics.create(productId = productId, productName = "환불 통계 상품", sellerId = 1L, categoryId = 1L)
        )
    }

    private fun refundQuantity(productId: Long): Long =
        jdbcTemplate.queryForObject(
            "SELECT total_refund_quantity FROM product_statistics WHERE product_id = ?",
            Long::class.java,
            productId
        )!!

    private fun refundAmount(productId: Long): BigDecimal =
        jdbcTemplate.queryForObject(
            "SELECT total_refund_amount FROM product_statistics WHERE product_id = ?",
            BigDecimal::class.java,
            productId
        )!!

    companion object {
        @JvmField
        @RegisterExtension
        val server = InventoryCommandServerPerClass()

        private const val PRODUCT_A = 7101L
        private const val PRODUCT_B = 7102L
        private val REFUND_SEQUENCE = AtomicLong(900_000L)
    }
}

@DisplayName("bucket 모드 환불 항목 요청 키 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=2", "inventory.semaphore.permits=64"])
class BucketRefundRequestKeyMySqlIntegrationTest : RefundRequestKeyScenarios() {

    override fun seedInventory(productId: Long, stockQuantity: Int) {
        inventoryRepository.saveAndFlush(Inventory.create(productId = productId, stockQuantity = stockQuantity))
        listOf(stockQuantity / 2, stockQuantity - stockQuantity / 2).forEachIndexed { bucketNo, stock ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
                productId, bucketNo, stock
            )
        }
    }

    override fun stock(productId: Long): Int =
        jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(stock_quantity), 0) FROM inventory_buckets WHERE product_id = ?",
            Int::class.java,
            productId
        )!!
}
