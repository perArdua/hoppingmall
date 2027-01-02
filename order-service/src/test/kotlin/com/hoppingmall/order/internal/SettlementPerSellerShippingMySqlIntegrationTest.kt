package com.hoppingmall.order.internal

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.RefundItem
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import com.hoppingmall.order.support.SeveralShippingsPerOrder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.jpa.repository.Query
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

@DisplayName("정산은 판매자마다 자기 배송이 도착한 날을 따른다 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SettlementPerSellerShippingMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var refundItemRepository: RefundItemRepository

    @Autowired
    private lateinit var internalOrderCloseService: InternalOrderCloseService

    @BeforeEach
    fun cleanRefundsAndShippings() {
        listOf("refund_items", "refunds", "shippings").forEach { jdbcTemplate.update("DELETE FROM $it") }
    }

    @Test
    fun 먼저_도착한_판매자의_항목만_자기_도착일에_주고_보내지_않은_판매자의_항목은_주지_않는다() {
        val order = order("SHIPPED", updatedAt = NOON.minusDays(1))
        shipping(order, SELLER_A, "DELIVERED", deliveredAt = NOON)
        val itemA = item(order, SELLER_A, 2)
        item(order, SELLER_B, 1)
        val refundA = refund(order, SELLER_A, itemA, 1, completedAt = NOON.plusDays(2))

        assertThat(offered()).containsExactlyInAnyOrder(
            Offered(0, SELLER_A, ITEM, itemA),
            Offered(2, SELLER_A, REFUND, refundA)
        )
    }

    @Test
    fun 도착한_뒤에_무슨_일이_있어도_항목의_정산일은_그대로다() {
        SeveralShippingsPerOrder.allow(jdbcTemplate) {
            val order = order("SHIPPED", updatedAt = NOON.minusDays(1))
            shipping(order, SELLER_A, "DELIVERED", deliveredAt = NOON)
            shipping(order, SELLER_B, "PREPARING", deliveredAt = null)
            val itemA = item(order, SELLER_A, 2)
            val itemB = item(order, SELLER_B, 1)
            val dayOfA = Offered(0, SELLER_A, ITEM, itemA)
            val dayOfB = Offered(2, SELLER_B, ITEM, itemB)

            assertThat(offeredItems()).containsExactly(dayOfA)

            moveShipping(order, SELLER_B, "CANCELLED", at = NOON.plusHours(1))
            assertThat(offeredItems()).containsExactly(dayOfA)

            moveShipping(order, SELLER_B, "IN_TRANSIT", at = NOON.plusDays(1))
            refund(order, SELLER_A, itemA, 1, completedAt = NOON.plusDays(1))
            assertThat(offeredItems()).containsExactly(dayOfA)

            moveShipping(order, SELLER_B, "DELIVERED", at = NOON.plusDays(2))
            moveOrder(order, "DELIVERED", at = NOON.plusDays(2))
            assertThat(offeredItems()).containsExactlyInAnyOrder(dayOfA, dayOfB)

            refund(order, SELLER_A, itemA, 1, completedAt = NOON.plusDays(3))
            assertThat(offeredItems()).containsExactlyInAnyOrder(dayOfA, dayOfB)

            refund(order, SELLER_B, itemB, 1, completedAt = NOON.plusDays(4), isFullRefund = true)
            assertThat(offeredItems()).containsExactlyInAnyOrder(dayOfA, dayOfB)

            internalOrderCloseService.close(order)
            assertThat(offeredItems()).containsExactlyInAnyOrder(dayOfA, dayOfB)
        }
    }

    @Test
    fun 보내기_전에_모두_환불된_판매자는_판매도_차감도_없다() {
        listOf(null, "CANCELLED", "FAILED").forEach { shippingOfB ->
            SeveralShippingsPerOrder.allow(jdbcTemplate) {
                listOf("refund_items", "refunds", "shippings", "order_items", "orders").forEach { jdbcTemplate.update("DELETE FROM $it") }
                val order = order("DELIVERED", updatedAt = NOON.plusDays(1), deliveredAt = NOON)
                shipping(order, SELLER_A, "DELIVERED", deliveredAt = NOON)
                shippingOfB?.let { shipping(order, SELLER_B, it, deliveredAt = null) }
                val itemA = item(order, SELLER_A, 1)
                val itemB = item(order, SELLER_B, 2)
                refund(order, SELLER_B, itemB, 1, completedAt = NOON.minusDays(1))
                refund(order, SELLER_B, itemB, 1, completedAt = NOON.plusDays(1))

                assertThat(offered()).containsExactly(Offered(0, SELLER_A, ITEM, itemA))

                val refundA = refund(order, SELLER_A, itemA, 1, completedAt = NOON.plusDays(3), isFullRefund = true)
                internalOrderCloseService.close(order)

                assertThat(offered()).containsExactlyInAnyOrder(
                    Offered(0, SELLER_A, ITEM, itemA),
                    Offered(3, SELLER_A, REFUND, refundA)
                )
                assertThat(sellersOfShippings(order)).contains(SELLER_A).doesNotContainNull()
            }
        }
    }

    @Test
    fun 가는_중에_모두_환불된_판매자의_판매와_차감은_물건이_도착한_날에_한_번씩_나온다() {
        SeveralShippingsPerOrder.allow(jdbcTemplate) {
            val order = order("DELIVERED", updatedAt = NOON.plusDays(1), deliveredAt = NOON)
            shipping(order, SELLER_A, "DELIVERED", deliveredAt = NOON)
            shipping(order, SELLER_B, "IN_TRANSIT", deliveredAt = null)
            val itemA = item(order, SELLER_A, 1)
            val itemB = item(order, SELLER_B, 1)
            val refundB = refund(order, SELLER_B, itemB, 1, completedAt = NOON.plusDays(1))
            assertThat(offered()).containsExactly(Offered(0, SELLER_A, ITEM, itemA))

            moveShipping(order, SELLER_B, "DELIVERED", at = NOON.plusDays(3))

            assertThat(offered()).containsExactlyInAnyOrder(
                Offered(0, SELLER_A, ITEM, itemA),
                Offered(3, SELLER_B, ITEM, itemB),
                Offered(3, SELLER_B, REFUND, refundB)
            )
        }
    }

    @Test
    fun 옛_규칙으로_주문_전체가_완료된_주문은_보내지_않은_판매자도_그날에_주고_뒤의_환불을_차감한다() {
        val order = order("DELIVERED", updatedAt = NOON.plusNanos(5_000_000), deliveredAt = NOON)
        shipping(order, SELLER_A, "DELIVERED", deliveredAt = NOON)
        val itemA = item(order, SELLER_A, 1)
        val itemB = item(order, SELLER_B, 3)
        val earlyRefund = refund(order, SELLER_B, itemB, 1, completedAt = NOON.minusDays(1))
        val sales = listOf(Offered(0, SELLER_A, ITEM, itemA), Offered(0, SELLER_B, ITEM, itemB))
        val deductions = mutableListOf(Offered(0, SELLER_B, REFUND, earlyRefund))
        assertThat(offered()).containsExactlyInAnyOrderElementsOf(sales + deductions)

        deductions += Offered(1, SELLER_B, REFUND, refund(order, SELLER_B, itemB, 1, completedAt = NOON.plusDays(1)))
        assertThat(offered()).containsExactlyInAnyOrderElementsOf(sales + deductions)

        deductions += Offered(2, SELLER_B, REFUND, refund(order, SELLER_B, itemB, 1, completedAt = NOON.plusDays(2)))
        assertThat(offered()).containsExactlyInAnyOrderElementsOf(sales + deductions)

        deductions += Offered(
            3, SELLER_A, REFUND, refund(order, SELLER_A, itemA, 1, completedAt = NOON.plusDays(3), isFullRefund = true)
        )
        assertThat(offered()).containsExactlyInAnyOrderElementsOf(sales + deductions)

        internalOrderCloseService.close(order)
        assertThat(offered()).containsExactlyInAnyOrderElementsOf(sales + deductions)
        assertThat(sellersOfShippings(order)).containsExactly(null)
    }

    @Test
    fun 판매자가_빈_배송과_도착_시각이_빈_배송과_도착하지_않은_배송의_옛_주문은_지금까지와_같다() {
        listOf("PAID", "SHIPPED").forEach { status ->
            order(status, updatedAt = NOON).also {
                shipping(it, null, "DELIVERED", deliveredAt = NOON)
                item(it, SELLER_A, 1)
                item(it, SELLER_B, 1)
            }
            order(status, updatedAt = NOON).also {
                shipping(it, SELLER_A, "DELIVERED", deliveredAt = null)
                item(it, SELLER_A, 1)
            }
        }
        val kept = listOf(null, "IN_TRANSIT", "FAILED").flatMap { shippingStatus ->
            val order = order("DELIVERED", updatedAt = NOON.plusDays(1), deliveredAt = NOON)
            shippingStatus?.let { shipping(order, SELLER_A, it, deliveredAt = null) }
            val item = item(order, SELLER_A, 1)
            val refund = refund(order, SELLER_A, item, 1, completedAt = NOON.minusDays(1))
            listOf(Offered(1, SELLER_A, ITEM, item), Offered(1, SELLER_A, REFUND, refund))
        }

        assertThat(offered()).containsExactlyInAnyOrderElementsOf(kept)
    }

    @Test
    fun 판매자가_하나인_주문을_닫아도_배송의_판매자는_그대로다() {
        val order = order("DELIVERED", updatedAt = NOON, deliveredAt = NOON)
        shipping(order, SELLER_A, "DELIVERED", deliveredAt = NOON)
        refund(order, SELLER_A, item(order, SELLER_A, 1), 1, completedAt = NOON.plusDays(1), isFullRefund = true)

        internalOrderCloseService.close(order)

        assertThat(sellersOfShippings(order)).containsExactly(SELLER_A)
    }

    @Test
    fun 정산_조회는_배송을_주문_번호의_키로_읽고_표_전체를_훑지_않는다() {
        writeDeliveredOrdersOfManySellers()

        listOf(OrderItemRepository::class.java, RefundItemRepository::class.java).forEach { repository ->
            val query = repository.methods.single { it.name.endsWith("BySellerAndPeriod") }.getAnnotation(Query::class.java).value
            val plan = NamedParameterJdbcTemplate(jdbcTemplate).queryForList(
                "EXPLAIN $query",
                mapOf("sellerId" to SELLER_A, "startDate" to DAY.atStartOfDay(), "endDate" to DAY.plusDays(1).atStartOfDay())
            )

            val shippings = plan.filter { it["table"] in listOf("s", "others") }
            assertThat(shippings).describedAs(plan.joinToString("\n")).hasSize(2)
            assertThat(shippings.map { it["key"] }).describedAs(plan.joinToString("\n")).containsOnly("uk_shippings_order_id")
            assertThat(plan.map { it["type"] }).describedAs(plan.joinToString("\n")).doesNotContain("ALL", "index")
        }
    }

    private fun writeDeliveredOrdersOfManySellers() {
        val numbers = "WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 1000)"
        jdbcTemplate.update(
            """
            INSERT INTO orders (buyer_id, total_amount, status, cancel_retry_count, created_at, updated_at, delivered_at)
            $numbers SELECT i, 10000, 'DELIVERED', 0, ?, ?, ? FROM n
            """,
            NOON, NOON, NOON
        )
        jdbcTemplate.update(
            """
            INSERT INTO order_items (order_id, seller_id, product_id, product_name, product_price, quantity, total_price, created_at)
            SELECT id, IF(buyer_id % 50 = 0, $SELLER_A, 1000 + buyer_id % 50), 1, '상품', 10000, 1, 10000, ? FROM orders
            """,
            NOON
        )
        jdbcTemplate.update(
            """
            INSERT INTO shippings (order_id, buyer_id, seller_id, status, attempt, carrier_name, tracking_number,
                                   recipient_name, recipient_phone, recipient_address, created_at, updated_at, delivered_at)
            SELECT order_id, 1, seller_id, 'DELIVERED', 1, 'CJ', 'TRK', '홍길동', '010', '서울', ?, ?, ? FROM order_items
            """,
            NOON, NOON, NOON
        )
        jdbcTemplate.update(
            """
            INSERT INTO refunds (order_id, payment_id, buyer_id, seller_id, status, reason, refund_amount, is_full_refund,
                                 return_shipping_fee, point_refund_amount, completed_at, created_at)
            SELECT order_id, 1, 1, seller_id, 'COMPLETED', 'CHANGE_OF_MIND', 10000, 1, 0, 0, ?, ? FROM order_items
            """,
            NOON, NOON
        )
        jdbcTemplate.update(
            """
            INSERT INTO refund_items (refund_id, order_item_id, product_id, product_name, product_price, quantity, refund_price, created_at)
            SELECT id, 1, 1, '상품', 10000, 1, 10000, ? FROM refunds
            """,
            NOON
        )
        jdbcTemplate.queryForList("ANALYZE TABLE orders, order_items, shippings, refunds, refund_items")
    }

    private fun offeredItems(): List<Offered> = offered().filter { it.kind == ITEM }

    private fun offered(): List<Offered> = (-2L..6L).flatMap { day ->
        val from = DAY.plusDays(day).atStartOfDay()
        listOf(SELLER_A, SELLER_B).flatMap { seller ->
            orderItemRepository.findDeliveredItemsBySellerAndPeriod(seller, from, from.plusDays(1))
                .map { Offered(day, seller, ITEM, it.id!!) } +
                refundItemRepository.findSettlementRefundsBySellerAndPeriod(seller, from, from.plusDays(1))
                    .map { Offered(day, seller, REFUND, it.refundId) }
        }
    }

    private fun sellersOfShippings(orderId: Long): List<Long?> =
        shippingRepository.findAllByOrderIdOrderById(orderId).map { it.sellerId }

    private fun order(status: String, updatedAt: LocalDateTime, deliveredAt: LocalDateTime? = null): Long {
        val id = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))).id!!
        jdbcTemplate.update("UPDATE orders SET status = ?, updated_at = ?, delivered_at = ? WHERE id = ?", status, updatedAt, deliveredAt, id)
        return id
    }

    private fun moveOrder(orderId: Long, status: String, at: LocalDateTime) {
        jdbcTemplate.update("UPDATE orders SET status = ?, updated_at = ?, delivered_at = ? WHERE id = ?", status, at, at, orderId)
    }

    private fun shipping(orderId: Long, sellerId: Long?, status: String, deliveredAt: LocalDateTime?) {
        val id = shippingRepository.saveAndFlush(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "CJ", trackingNumber = "TRK-$orderId", recipientName = "홍길동",
                recipientPhone = "010-0000-0000", recipientAddress = "서울", sellerId = sellerId
            )
        ).id!!
        jdbcTemplate.update(
            "UPDATE shippings SET status = ?, updated_at = ?, delivered_at = ? WHERE id = ?",
            status, deliveredAt ?: NOON, deliveredAt, id
        )
    }

    private fun moveShipping(orderId: Long, sellerId: Long, status: String, at: LocalDateTime) {
        jdbcTemplate.update(
            "UPDATE shippings SET status = ?, updated_at = ?, delivered_at = ? WHERE order_id = ? AND seller_id = ?",
            status, at, at.takeIf { status == "DELIVERED" }, orderId, sellerId
        )
    }

    private fun item(orderId: Long, sellerId: Long, quantity: Int): Long =
        orderItemRepository.saveAndFlush(
            OrderItem.create(
                orderId = orderId, sellerId = sellerId, productId = 100L,
                productName = "상품", productPrice = PRICE, quantity = quantity
            )
        ).id!!

    private fun refund(
        orderId: Long,
        sellerId: Long,
        itemId: Long,
        quantity: Int,
        completedAt: LocalDateTime,
        isFullRefund: Boolean = false
    ): Long {
        val id = refundRepository.saveAndFlush(
            Refund.create(
                orderId = orderId, paymentId = 900L, buyerId = BUYER_ID, sellerId = sellerId,
                reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
                refundAmount = PRICE.multiply(quantity.toBigDecimal()), isFullRefund = isFullRefund
            )
        ).id!!
        refundItemRepository.saveAndFlush(
            RefundItem.create(
                refundId = id, orderItemId = itemId, productId = 100L, productName = "상품", productPrice = PRICE, quantity = quantity
            )
        )
        jdbcTemplate.update("UPDATE refunds SET status = 'COMPLETED', completed_at = ? WHERE id = ?", completedAt, id)
        return id
    }

    private data class Offered(val day: Long, val sellerId: Long, val kind: String, val id: Long)

    companion object {
        private const val ITEM = "항목"
        private const val REFUND = "환불"
        private const val BUYER_ID = 3L
        private const val SELLER_A = 861L
        private const val SELLER_B = 862L
        private val PRICE = BigDecimal("10000")
        private val DAY: LocalDate = LocalDate.of(2026, 12, 14)
        private val NOON: LocalDateTime = DAY.atTime(12, 0)
    }
}
