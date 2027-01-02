package com.hoppingmall.product.internal

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

@AutoConfigureMockMvc
@DisplayName("한 주문 항목의 재고 복원 요청이 두 번 올 때 product의 지금 동작 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=2", "inventory.semaphore.permits=64"])
class StockRestoredTwiceMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var inventoryRepository: InventoryRepository

    @Autowired
    private lateinit var inventoryCommandService: InventoryCommandService

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    @Test
    fun 요청_키_없는_재고_증가가_두_번_오면_지금은_두_번_모두_더해_주문_전보다_많아진다() {
        seedInventory()
        reserve()

        repeat(2) { increase(requestKey = null) }

        assertThat(stock()).isEqualTo(STOCK_BEFORE_ORDER + QUANTITY)
    }

    @Test
    fun 환불의_재고_증가와_선점_예약_취소가_모두_오면_지금은_둘_다_더해_주문_전보다_많아진다() {
        seedInventory()
        val reservationId = reserve()

        increase(requestKey = "refund-reserved-item-1")
        cancel("batch-cancel", reservationId)
        cancel("batch-cancel-confirmed", reservationId)

        assertThat(stock()).isEqualTo(STOCK_BEFORE_ORDER + QUANTITY)
    }

    @Test
    fun 환불의_재고_증가와_확정_예약_취소가_모두_오면_지금은_둘_다_더해_주문_전보다_많아진다() {
        seedInventory()
        val reservationId = reserve()
        inventoryCommandService.confirmReservations(listOf(reservationId))

        increase(requestKey = "refund-confirmed-item-1")
        cancel("batch-cancel", reservationId)
        cancel("batch-cancel-confirmed", reservationId)

        assertThat(stock()).isEqualTo(STOCK_BEFORE_ORDER + QUANTITY)
    }

    private fun seedInventory() {
        inventoryRepository.saveAndFlush(Inventory.create(productId = PRODUCT_ID, stockQuantity = STOCK_BEFORE_ORDER))
        repeat(2) { bucketNo ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
                PRODUCT_ID, bucketNo, STOCK_BEFORE_ORDER / 2
            )
        }
    }

    private fun reserve(): String {
        val reservationId = inventoryCommandService.reserveStock(PRODUCT_ID, QUANTITY)
        assertThat(stock()).isEqualTo(STOCK_BEFORE_ORDER - QUANTITY)
        return reservationId
    }

    private fun increase(requestKey: String?) {
        mockMvc.post("/internal/api/v1/inventory/$PRODUCT_ID/increase") {
            param("quantity", QUANTITY.toString())
            header("X-Internal-Token", internalToken)
            if (requestKey != null) header("X-Request-Key", requestKey)
        }.andExpect { status { isOk() } }
    }

    private fun cancel(path: String, reservationId: String) {
        mockMvc.post("/internal/api/v1/inventory/reservations/$path") {
            header("X-Internal-Token", internalToken)
            contentType = MediaType.APPLICATION_JSON
            content = """["$reservationId"]"""
        }.andExpect { status { isOk() } }
    }

    private fun stock(): Int = jdbcTemplate.queryForObject(
        "SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, PRODUCT_ID
    )!!

    companion object {
        private const val PRODUCT_ID = 7201L
        private const val STOCK_BEFORE_ORDER = 10
        private const val QUANTITY = 3
    }
}
