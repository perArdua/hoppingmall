package com.hoppingmall.product.internal

import com.hoppingmall.product.common.enums.ProductStatus
import com.hoppingmall.product.grpc.GrpcProductQueryService
import com.hoppingmall.product.grpc.ProductIdRequest
import com.hoppingmall.product.grpc.ProductIdsRequest
import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.dto.request.InventoryAdjustRequest
import com.hoppingmall.product.inventory.dto.request.InventoryInitRequest
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.InventoryQueryService
import com.hoppingmall.product.product.domain.Product
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.product.dto.response.ProductResponse
import com.hoppingmall.product.product.service.ProductQueryService
import com.hoppingmall.product.product.service.ProductStockReader
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.TestPropertySource
import java.math.BigDecimal

abstract class ProductStockForOtherServicesScenarios : MySqlIntegrationTestSupport() {

    @Autowired
    protected lateinit var grpcProductQueryService: GrpcProductQueryService

    @Autowired
    protected lateinit var internalProductController: InternalProductController

    @Autowired
    protected lateinit var inventoryCommandService: InventoryCommandService

    @Autowired
    protected lateinit var inventoryRepository: InventoryRepository

    @Autowired
    private lateinit var productRepository: ProductRepository

    @Autowired
    private lateinit var productStockReader: ProductStockReader

    protected abstract val stockSelectsPerRead: Long

    @AfterEach
    fun deleteProducts() {
        jdbcTemplate.update("DELETE FROM products WHERE seller_id = ?", SELLER_ID)
    }

    @Test
    fun 예약으로_다_팔린_상품은_재고_수량_0을_돌려준다() {
        val productId = productWithStock(8)

        inventoryCommandService.reserveStock(productId, 8)

        assertThat(stockReads(productId)).isEqualTo(StockReads.all(0))
    }

    @Test
    fun 예약한_만큼_줄어든_재고_수량을_돌려준다() {
        val productId = productWithStock(8)

        inventoryCommandService.reserveStock(productId, 3)

        assertThat(stockReads(productId)).isEqualTo(StockReads.all(5))
    }

    @Test
    fun 예약을_취소하면_돌아온_재고_수량을_돌려준다() {
        val productId = productWithStock(8)
        val reservationId = inventoryCommandService.reserveStock(productId, 8)
        assertThat(stockReads(productId)).isEqualTo(StockReads.all(0))

        inventoryCommandService.cancelReservation(reservationId)

        assertThat(stockReads(productId)).isEqualTo(StockReads.all(8))
    }

    @Test
    fun 재고를_늘리는_조정_뒤에는_늘어난_재고_수량을_돌려준다() {
        val productId = productWithStock(0)

        inventoryCommandService.adjustStock(productId, InventoryAdjustRequest(delta = 5))

        assertThat(stockReads(productId)).isEqualTo(StockReads.all(5))
    }

    @Test
    fun 여러_상품을_한_번에_조회하면_상품마다_지금_재고_수량을_돌려준다() {
        val soldOut = productWithStock(8)
        val partlyReserved = productWithStock(5)
        val untouched = productWithStock(16)
        val noInventory = product()
        inventoryCommandService.batchReserveStock(listOf(soldOut to 8, partlyReserved to 2))
        val productIds = listOf(soldOut, partlyReserved, untouched, noInventory)
        val expected = mapOf(soldOut to 0, partlyReserved to 3, untouched to 16, noInventory to 0)

        assertThat(grpcStocks(productIds)).isEqualTo(expected)
        assertThat(httpStocks(productIds)).isEqualTo(expected)
    }

    @Test
    fun 재고_정보가_없는_상품은_재고_수량_0을_돌려준다() {
        val productId = product()

        assertThat(stockReads(productId)).isEqualTo(StockReads.all(0))
    }

    @Test
    fun 재고_읽기는_트랜잭션을_열지_않고_재고_SELECT만_보낸다() {
        val productId = productWithStock(8)
        val otherProductId = productWithStock(5)

        assertThat(statementsSentBy { productStockReader.stock(productId) })
            .isEqualTo(mapOf(STOCK_SELECT to stockSelectsPerRead))
        assertThat(statementsSentBy { productStockReader.stocks(listOf(productId, otherProductId)) })
            .isEqualTo(mapOf(STOCK_SELECT to stockSelectsPerRead))
    }

    @Test
    fun 상품_상세의_재고_여부는_읽기_전용_트랜잭션_하나_안에서_읽는다() {
        val productId = productWithStock(8)
        val response = ProductResponse.from(productRepository.findById(productId).orElseThrow(), emptyList(), null)

        assertThat(statementsSentBy { productStockReader.withInStock(response) })
            .containsEntry(STOCK_SELECT, stockSelectsPerRead)
            .containsEntry("SET SESSION TRANSACTION READ ONLY", 1L)
            .containsEntry("COMMIT", 1L)
            .doesNotContainKey("ROLLBACK")
    }

    protected fun stockReads(productId: Long) = StockReads(
        grpcSingle = runBlocking {
            grpcProductQueryService.findProductById(ProductIdRequest.newBuilder().setProductId(productId).build())
        }.stockQuantity,
        grpcList = grpcStocks(listOf(productId)).getValue(productId),
        httpSingle = internalProductController.getProduct(productId).body!!.stockQuantity,
        httpList = httpStocks(listOf(productId)).getValue(productId)
    )

    protected fun product(): Long =
        productRepository.saveAndFlush(
            Product.create(SELLER_ID, CATEGORY_ID, "재고 조회 상품", "설명", BigDecimal("1000"), ProductStatus.AVAILABLE)
        ).id!!

    private fun productWithStock(stock: Int): Long =
        product().also { inventoryCommandService.initStock(InventoryInitRequest(productId = it, stockQuantity = stock)) }

    private fun grpcStocks(productIds: List<Long>): Map<Long, Int> =
        runBlocking {
            grpcProductQueryService.findProductsByIds(ProductIdsRequest.newBuilder().addAllProductIds(productIds).build())
        }.productsList.associate { it.id to it.stockQuantity }

    private fun httpStocks(productIds: List<Long>): Map<Long, Int> =
        internalProductController.getProductsByIds(productIds).body!!.associate { it.id to it.stockQuantity }

    private fun statementsSentBy(read: () -> Unit): Map<String, Long> =
        (1..MEASURE_ROUNDS)
            .map {
                val before = statementCounts()
                read()
                statementCounts().mapValues { (kind, count) -> count - (before[kind] ?: 0L) }
            }
            .reduce { fewest, sent -> fewest.mapValues { (kind, count) -> minOf(count, sent[kind] ?: 0L) } }
            .filterValues { it > 0L }

    private fun statementCounts(): Map<String, Long> =
        jdbcTemplate.query(
            """
            SELECT DIGEST_TEXT, COUNT_STAR FROM performance_schema.events_statements_summary_by_digest
            WHERE SCHEMA_NAME = DATABASE() AND DIGEST_TEXT IS NOT NULL
            """.trimIndent()
        ) { rs, _ -> rs.getString(1) to rs.getLong(2) }
            .mapNotNull { (digest, count) -> statementKind(digest)?.let { it to count } }
            .groupingBy { it.first }
            .fold(0L) { total, (_, count) -> total + count }

    private fun statementKind(digest: String): String? = when {
        TRANSACTION_STATEMENT.containsMatchIn(digest) -> digest
        digest.startsWith("SELECT") && STOCK_TABLES.any { it in digest } -> STOCK_SELECT
        else -> null
    }

    protected data class StockReads(val grpcSingle: Int, val grpcList: Int, val httpSingle: Int, val httpList: Int) {
        companion object {
            fun all(stock: Int) = StockReads(stock, stock, stock, stock)
        }
    }

    protected companion object {
        const val SELLER_ID = 97_600L
        const val CATEGORY_ID = 1L
        const val STOCK_SELECT = "재고 SELECT"
        const val MEASURE_ROUNDS = 3
        val STOCK_TABLES = listOf("`inventories`", "`inventory_buckets`")
        val TRANSACTION_STATEMENT = Regex("^(COMMIT|ROLLBACK|BEGIN|START TRANSACTION|SET SESSION TRANSACTION|SET `autocommit`)")
    }
}

@DisplayName("다른 서비스가 받는 상품 재고 수량 MySQL 통합 테스트 (single 모드)")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=single"])
class SingleProductStockForOtherServicesMySqlIntegrationTest : ProductStockForOtherServicesScenarios() {

    override val stockSelectsPerRead = 1L
}

@DisplayName("다른 서비스가 받는 상품 재고 수량 MySQL 통합 테스트 (bucket 모드)")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=64"])
class BucketProductStockForOtherServicesMySqlIntegrationTest : ProductStockForOtherServicesScenarios() {

    override val stockSelectsPerRead = 2L

    @Autowired
    private lateinit var productQueryService: ProductQueryService

    @Autowired
    private lateinit var inventoryQueryService: InventoryQueryService

    @Test
    fun 버킷이_아직_없는_상품은_첫_예약이_버킷을_만들_때_쓰는_재고_행의_수량을_돌려준다() {
        val productId = product()
        inventoryRepository.saveAndFlush(Inventory.create(productId = productId, stockQuantity = 10))
        assertThat(stockReads(productId)).isEqualTo(StockReads.all(10))

        inventoryCommandService.reserveStock(productId, 4)

        assertThat(stockReads(productId)).isEqualTo(StockReads.all(6))
    }

    @Test
    fun 버킷이_아직_없는_상품은_상품_목록에서도_같은_재고_수량으로_나온다() {
        val productId = product()
        inventoryRepository.saveAndFlush(Inventory.create(productId = productId, stockQuantity = 10))

        val listed = productQueryService.getProductsBySellerIdWithStock(SELLER_ID, PageRequest.of(0, 10)).content.single()

        assertThat(listed.id).isEqualTo(productId)
        assertThat(listed.stockQuantity).isEqualTo(10)
        assertThat(listed.inStock).isTrue()
    }

    @Test
    fun 버킷이_아직_없는_상품의_재고_조회는_재고_행의_수량을_돌려주고_첫_예약이_버킷을_만들면_캐시가_비워져_줄어든_수량을_돌려준다() {
        val reservedAlone = product()
        val reservedInBatch = product()
        inventoryRepository.saveAndFlush(Inventory.create(productId = reservedAlone, stockQuantity = 10))
        inventoryRepository.saveAndFlush(Inventory.create(productId = reservedInBatch, stockQuantity = 10))
        assertThat(inventoryQueryService.getStock(reservedAlone).stockQuantity).isEqualTo(10)
        assertThat(inventoryQueryService.getStock(reservedInBatch).stockQuantity).isEqualTo(10)

        inventoryCommandService.reserveStock(reservedAlone, 4)
        inventoryCommandService.batchReserveStock(listOf(reservedInBatch to 3))

        assertThat(inventoryQueryService.getStock(reservedAlone).stockQuantity).isEqualTo(6)
        val deadline = System.currentTimeMillis() + 5_000L
        while (inventoryQueryService.getStock(reservedInBatch).stockQuantity != 7 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertThat(inventoryQueryService.getStock(reservedInBatch).stockQuantity).isEqualTo(7)
    }
}
