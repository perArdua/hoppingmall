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
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.order.support.SeveralShippingsPerOrder
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.math.BigDecimal
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalDateTime

@DisplayName("정산일을 배송의 도착 시각에서 읽어도 정산 대상이 그대로인지 MySQL에서 비교")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SettlementShippingDeliveredAtMySqlIntegrationTest : MySqlJpaTestSupport() {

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

    @BeforeEach
    fun cleanRefundsAndShippings() {
        listOf("refund_items", "refunds", "shippings").forEach { jdbcTemplate.update("DELETE FROM $it") }
    }

    @Test
    fun 옛_모양의_행을_V12로_채운_뒤_새_조회는_모든_날에_옛_조회와_같은_항목과_환불을_같은_금액으로_준다() {
        writeRowsOfOldShape()
        val before = offeredByOldQueries()
        assertThat(before.map { it.day }.toSet()).hasSizeGreaterThanOrEqualTo(4)
        assertThat(before.map { it.kind }.toSet()).containsExactlyInAnyOrder(ITEM, REFUND)

        backfillStatements().forEach { jdbcTemplate.update(it) }

        assertThat(offeredByNewQueries()).containsExactlyInAnyOrderElementsOf(before)
        assertThat(offeredByOldQueries()).containsExactlyInAnyOrderElementsOf(before)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        value = [
            "주문의 delivered_at으로 채움|THEN o.`updated_at`|THEN o.`delivered_at`",
            "배송의 updated_at으로만 채움|THEN o.`updated_at`|THEN s.`updated_at`",
            "환불된 주문도 주문의 updated_at으로 채움|THEN s.`updated_at`|THEN o.`updated_at`",
            "판매자가 여럿인 주문에도 판매자를 채움|IF(MIN(oi.`seller_id`) = MAX(oi.`seller_id`)|IF(COUNT(*) > 0"
        ]
    )
    fun V12가_다른_값으로_채웠다면_비교가_어긋난다(name: String, original: String, altered: String) {
        writeRowsOfOldShape()
        val before = offeredByOldQueries()
        val statements = backfillStatements().joinToString(";")
        assertThat(statements).contains(original)

        statements.replace(original, altered).split(";").forEach { jdbcTemplate.update(it) }

        assertThat(offeredByNewQueries().toSet()).isNotEqualTo(before.toSet())
    }

    @Test
    fun V12의_채우기는_커밋하기_전까지_배송_행만_잠그고_주문과_항목은_잠그지_않는다() {
        writeRowsOfOldShape()

        assertThat(inOpenTransaction(backfillTransaction()) { lockedTables() }).containsExactly("shippings")
        assertThat(lockedTables()).isEmpty()
    }

    @Test
    fun 다른_연결이_잠근_표는_잠긴_것으로_읽는다() {
        writeRowsOfOldShape()

        listOf("orders", "order_items", "shippings").forEach { table ->
            assertThat(inOpenTransaction(listOf("SELECT id FROM $table FOR SHARE")) { lockedTables() }).containsExactly(table)
        }
    }

    @Test
    fun 격리_수준을_낮추지_않으면_주문과_항목도_잠긴다() {
        writeRowsOfOldShape()

        assertThat(inOpenTransaction(backfillTransaction() - READ_COMMITTED) { lockedTables() })
            .containsExactly("orders", "order_items", "shippings")
    }

    @Test
    fun V12는_주문과_항목을_조인해_채운_것과_같은_값을_적는다() {
        writeRowsOfOldShape()
        jdbcTemplate.update("UPDATE order_items SET deleted_at = ? WHERE seller_id = ?", NOON, OTHER_SELLER_ID)
        shipping(order("DELIVERED", updatedAt = NOON, deliveredAt = NOON), "DELIVERED", updatedAt = MIDNIGHT)

        val joined = inOpenTransaction(listOf(READ_COMMITTED) + JOINED_BACKFILL) { shippingRows(it) }
        val filled = inOpenTransaction(backfillTransaction()) { shippingRows(it) }

        assertThat(joined.map { it.substringAfter('|') }.toSet()).hasSizeGreaterThan(4)
        assertThat(filled).containsExactlyElementsOf(joined)
    }

    @Test
    fun 배포_중에_옛_인스턴스가_도착_시각_없이_남긴_배송도_옛_조회와_같은_날에_준다() {
        backfillStatements().forEach { jdbcTemplate.update(it) }
        writeRowsOfOldShape()

        val expected = offeredByOldQueries()

        assertThat(expected).isNotEmpty()
        assertThat(offeredByNewQueries()).containsExactlyInAnyOrderElementsOf(expected)
    }

    @Test
    fun 배송_완료_뒤에_주문이_고쳐져도_정산한_항목을_다른_날에_다시_주지_않는다() {
        val order = order("DELIVERED", updatedAt = NOON, deliveredAt = NOON)
        shipping(order, "DELIVERED", updatedAt = NOON, sellerId = SELLER_ID, deliveredAt = NOON)
        val item = item(order, SELLER_ID)
        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?", NOON.plusDays(3), order)

        assertThat(offeredByOldQueries().map { it.day to it.id }).containsExactly(DAY.plusDays(3) to item)
        assertThat(offeredByNewQueries().map { it.day to it.id }).containsExactly(DAY to item)
    }

    @Test
    fun 배송이_둘인_주문은_항목과_환불을_자기_판매자가_도착한_날에_한_번씩만_준다() {
        SeveralShippingsPerOrder.allow(jdbcTemplate) {
            listOf("DELIVERED", "REFUNDED").forEach { status ->
                listOf("refund_items", "refunds", "shippings", "order_items", "orders").forEach { jdbcTemplate.update("DELETE FROM $it") }
                val order = order(status, updatedAt = NOON.plusDays(4), deliveredAt = NOON.plusDays(1))
                shipping(order, "DELIVERED", updatedAt = NOON.plusDays(5), sellerId = SELLER_ID, deliveredAt = NOON)
                shipping(order, "DELIVERED", updatedAt = NOON.plusDays(5), sellerId = OTHER_SELLER_ID, deliveredAt = NOON.plusDays(1))
                val item = item(order, SELLER_ID, quantity = 2)
                val otherItem = item(order, OTHER_SELLER_ID, quantity = 2)
                val refund = refund(order, SELLER_ID, item, completedAt = NOON.minusDays(1), returnShippingFee = "3000")
                val otherRefund = refund(order, OTHER_SELLER_ID, otherItem, completedAt = NOON.plusDays(2), returnShippingFee = "3000")

                assertThat(offeredByNewQueries()).containsExactlyInAnyOrder(
                    Offered(DAY, SELLER_ID, ITEM, item, "20000.00"),
                    Offered(DAY, SELLER_ID, REFUND, refund, "7000.00 3000.00"),
                    Offered(DAY.plusDays(1), OTHER_SELLER_ID, ITEM, otherItem, "20000.00"),
                    Offered(DAY.plusDays(2), OTHER_SELLER_ID, REFUND, otherRefund, "7000.00 3000.00")
                )
            }
        }
    }

    @Test
    fun 주문마다_배송을_여럿_허용하는_도우미는_본문이_실패해도_유니크_키를_되돌린다() {
        val order = order("PAID", updatedAt = NOON, deliveredAt = null)

        assertThatThrownBy {
            SeveralShippingsPerOrder.allow(jdbcTemplate) {
                shipping(order, "PREPARING", updatedAt = NOON, sellerId = SELLER_ID)
                shipping(order, "PREPARING", updatedAt = NOON, sellerId = OTHER_SELLER_ID)
                throw IllegalStateException("본문 실패")
            }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(shippingRepository.findAllByOrderIdOrderById(order).map { it.sellerId }).containsExactly(SELLER_ID)
        assertThatThrownBy { shipping(order, "PREPARING", updatedAt = NOON, sellerId = OTHER_SELLER_ID) }
            .isInstanceOf(DataIntegrityViolationException::class.java)
    }

    private fun writeRowsOfOldShape() {
        val sellerSets = listOf(listOf(SELLER_ID), listOf(SELLER_ID, SELLER_ID), listOf(SELLER_ID, OTHER_SELLER_ID))
        val arrivals = listOf(NOON, LAST_MOMENT, MIDNIGHT)
        sellerSets.forEach { sellers ->
            arrivals.forEach { arrivedAt ->
                delivered(sellers, orderUpdatedAt = arrivedAt, shippingUpdatedAt = arrivedAt, deliveredAt = arrivedAt)
                delivered(sellers, orderUpdatedAt = arrivedAt, shippingUpdatedAt = arrivedAt.minusDays(2), deliveredAt = arrivedAt.minusDays(2))
                refunded(sellers, shippingStatus = "DELIVERED", shippingUpdatedAt = arrivedAt, deliveredAt = arrivedAt.minusDays(1))
            }
            delivered(sellers, orderUpdatedAt = MIDNIGHT, shippingUpdatedAt = LAST_MOMENT, deliveredAt = LAST_MOMENT)
            delivered(sellers, orderUpdatedAt = LAST_MOMENT, shippingUpdatedAt = MIDNIGHT, deliveredAt = MIDNIGHT)
            delivered(sellers, orderUpdatedAt = NOON, shippingUpdatedAt = null, deliveredAt = NOON.minusDays(1))
            delivered(sellers, orderUpdatedAt = NOON, shippingUpdatedAt = NOON.minusDays(1), deliveredAt = NOON, shippingStatus = "IN_TRANSIT")
            refunded(sellers, shippingStatus = "IN_TRANSIT", shippingUpdatedAt = NOON, deliveredAt = null)
            refunded(sellers, shippingStatus = null, shippingUpdatedAt = null, deliveredAt = NOON)
            val paid = order("PAID", updatedAt = NOON, deliveredAt = null)
            shipping(paid, "DELIVERED", updatedAt = NOON)
            sellers.forEach { item(paid, it) }
        }
    }

    private fun delivered(
        sellers: List<Long>,
        orderUpdatedAt: LocalDateTime,
        shippingUpdatedAt: LocalDateTime?,
        deliveredAt: LocalDateTime,
        shippingStatus: String = "DELIVERED"
    ) {
        val order = order("DELIVERED", orderUpdatedAt, deliveredAt)
        shippingUpdatedAt?.let { shipping(order, shippingStatus, updatedAt = it) }
        sellers.forEach { sellerId ->
            val item = item(order, sellerId, quantity = 5)
            REFUND_TIMES.forEach { refund(order, sellerId, item, completedAt = it, returnShippingFee = "3000") }
        }
    }

    private fun refunded(sellers: List<Long>, shippingStatus: String?, shippingUpdatedAt: LocalDateTime?, deliveredAt: LocalDateTime?) {
        val order = order("REFUNDED", updatedAt = NOON.plusDays(3), deliveredAt = deliveredAt)
        shippingStatus?.let { shipping(order, it, updatedAt = shippingUpdatedAt!!) }
        sellers.forEach { sellerId ->
            val item = item(order, sellerId, quantity = 2)
            refund(order, sellerId, item, completedAt = NOON.minusDays(1), returnShippingFee = "0")
            refund(order, sellerId, item, completedAt = NOON.plusDays(3), returnShippingFee = "3000")
        }
    }

    private fun migrationStatements(): List<String> =
        javaClass.getResource(MIGRATION)!!.readText().split(";").map { it.trim() }.filter { it.isNotEmpty() }

    private fun backfillStatements(): List<String> =
        migrationStatements().filter { it.startsWith("UPDATE") }.also { assertThat(it).hasSize(2) }

    private fun backfillTransaction(): List<String> =
        migrationStatements().dropWhile { it != "COMMIT" }
            .also { assertThat(it).isEqualTo(listOf("COMMIT", READ_COMMITTED) + backfillStatements()) }

    private fun <T> inOpenTransaction(statements: List<String>, read: (Connection) -> T): T =
        jdbcTemplate.dataSource!!.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
                read(connection)
            } finally {
                connection.rollback()
            }
        }

    private fun lockedTables(): List<String> = listOf("orders", "order_items", "shippings").filter { table ->
        try {
            assertThat(jdbcTemplate.queryForList("SELECT id FROM $table FOR UPDATE NOWAIT")).isNotEmpty()
            false
        } catch (e: DataAccessException) {
            assertThat((e.rootCause as SQLException).errorCode).isEqualTo(LOCK_NOWAIT_ERROR)
            true
        }
    }

    private fun shippingRows(connection: Connection): List<String> =
        JdbcTemplate(SingleConnectionDataSource(connection, true)).queryForList(
            "SELECT CONCAT_WS('|', id, IFNULL(seller_id, 'NULL'), IFNULL(CAST(delivered_at AS CHAR), 'NULL'), CAST(updated_at AS CHAR)) " +
                "FROM shippings ORDER BY id",
            String::class.java
        )

    private fun offeredByOldQueries(): List<Offered> = offered { sellerId, from, to ->
        val params = mapOf("sellerId" to sellerId, "startDate" to from, "endDate" to to)
        val named = NamedParameterJdbcTemplate(jdbcTemplate)
        named.query(OLD_ITEM_QUERY, params) { rs, _ -> Triple(ITEM, rs.getLong("id"), rs.getBigDecimal("total_price").toPlainString()) } +
            named.query(OLD_REFUND_QUERY, params) { rs, _ ->
                Triple(REFUND, rs.getLong("refundId"), "${rs.getBigDecimal("saleAmount").toPlainString()} ${rs.getBigDecimal("returnShippingFee").toPlainString()}")
            }
    }

    private fun offeredByNewQueries(): List<Offered> = offered { sellerId, from, to ->
        orderItemRepository.findDeliveredItemsBySellerAndPeriod(sellerId, from, to)
            .map { Triple(ITEM, it.id!!, it.totalPrice.toPlainString()) } +
            refundItemRepository.findSettlementRefundsBySellerAndPeriod(sellerId, from, to)
                .map { Triple(REFUND, it.refundId, "${it.saleAmount.toPlainString()} ${it.returnShippingFee.toPlainString()}") }
    }

    private fun offered(query: (Long, LocalDateTime, LocalDateTime) -> List<Triple<String, Long, String>>): List<Offered> =
        (-4L..6L).map { DAY.plusDays(it) }.flatMap { day ->
            listOf(SELLER_ID, OTHER_SELLER_ID).flatMap { sellerId ->
                query(sellerId, day.atStartOfDay(), day.plusDays(1).atStartOfDay())
                    .map { (kind, id, amounts) -> Offered(day, sellerId, kind, id, amounts) }
            }
        }

    private fun order(status: String, updatedAt: LocalDateTime, deliveredAt: LocalDateTime?): Long {
        val id = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))).id!!
        jdbcTemplate.update("UPDATE orders SET status = ?, updated_at = ?, delivered_at = ? WHERE id = ?", status, updatedAt, deliveredAt, id)
        return id
    }

    private fun shipping(orderId: Long, status: String, updatedAt: LocalDateTime, sellerId: Long? = null, deliveredAt: LocalDateTime? = null) {
        val id = shippingRepository.saveAndFlush(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "CJ", trackingNumber = "TRK-$orderId", recipientName = "홍길동",
                recipientPhone = "010-0000-0000", recipientAddress = "서울", sellerId = sellerId
            )
        ).id!!
        jdbcTemplate.update("UPDATE shippings SET status = ?, updated_at = ?, delivered_at = ? WHERE id = ?", status, updatedAt, deliveredAt, id)
    }

    private fun item(orderId: Long, sellerId: Long, quantity: Int = 1): Long =
        orderItemRepository.saveAndFlush(
            OrderItem.create(
                orderId = orderId, sellerId = sellerId, productId = 100L,
                productName = "상품", productPrice = PRICE, quantity = quantity
            )
        ).id!!

    private fun refund(orderId: Long, sellerId: Long, itemId: Long, completedAt: LocalDateTime, returnShippingFee: String): Long {
        val fee = BigDecimal(returnShippingFee)
        val id = refundRepository.saveAndFlush(
            Refund.create(
                orderId = orderId, paymentId = 900L, buyerId = BUYER_ID, sellerId = sellerId,
                reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
                refundAmount = PRICE.subtract(fee), isFullRefund = false, returnShippingFee = fee
            )
        ).id!!
        refundItemRepository.saveAndFlush(
            RefundItem.create(
                refundId = id, orderItemId = itemId, productId = 100L, productName = "상품", productPrice = PRICE, quantity = 1
            )
        )
        jdbcTemplate.update("UPDATE refunds SET status = 'COMPLETED', completed_at = ? WHERE id = ?", completedAt, id)
        return id
    }

    private data class Offered(val day: LocalDate, val sellerId: Long, val kind: String, val id: Long, val amounts: String)

    companion object {
        private const val MIGRATION = "/db/migration/V12__add_shippings_seller_id_and_delivered_at.sql"
        private const val READ_COMMITTED = "SET TRANSACTION ISOLATION LEVEL READ COMMITTED"
        private const val LOCK_NOWAIT_ERROR = 3572
        private const val ITEM = "항목"
        private const val REFUND = "환불"
        private const val BUYER_ID = 3L
        private const val SELLER_ID = 851L
        private const val OTHER_SELLER_ID = 852L
        private val PRICE = BigDecimal("10000")
        private val DAY: LocalDate = LocalDate.of(2026, 12, 14)
        private val NOON: LocalDateTime = DAY.atTime(12, 0)
        private val LAST_MOMENT: LocalDateTime = DAY.atTime(23, 59, 59, 999_999_000)
        private val MIDNIGHT: LocalDateTime = DAY.plusDays(1).atStartOfDay()
        private val REFUND_TIMES = listOf(NOON.minusDays(3), LAST_MOMENT, MIDNIGHT, NOON.plusDays(4))

        private val JOINED_BACKFILL = listOf(
            """
            UPDATE shippings s
            JOIN (
              SELECT order_id, MIN(seller_id) AS seller_id
              FROM order_items
              GROUP BY order_id
              HAVING MIN(seller_id) = MAX(seller_id)
            ) single_seller ON single_seller.order_id = s.order_id
            SET s.seller_id = single_seller.seller_id
            WHERE s.seller_id IS NULL
            """,
            """
            UPDATE shippings s
            JOIN orders o ON o.id = s.order_id
            SET s.delivered_at = CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END
            WHERE s.status = 'DELIVERED'
              AND s.delivered_at IS NULL
              AND o.status IN ('DELIVERED', 'REFUNDED')
            """
        )

        private val OLD_ITEM_QUERY = """
            SELECT oi.* FROM order_items oi
            JOIN orders o ON oi.order_id = o.id
            WHERE oi.seller_id = :sellerId
              AND (
                (o.status = 'DELIVERED' AND o.updated_at >= :startDate AND o.updated_at < :endDate)
                OR (
                  o.status = 'REFUNDED'
                  AND EXISTS (
                    SELECT 1 FROM shippings s
                    WHERE s.order_id = o.id
                      AND s.status = 'DELIVERED'
                      AND s.updated_at >= :startDate AND s.updated_at < :endDate
                      AND s.deleted_at IS NULL
                  )
                )
              )
              AND oi.deleted_at IS NULL
              AND o.deleted_at IS NULL
        """

        private val OLD_REFUND_QUERY = """
            SELECT r.id AS refundId,
                   SUM(ri.product_price * ri.quantity) - r.return_shipping_fee AS saleAmount,
                   r.return_shipping_fee AS returnShippingFee
            FROM refunds r
            JOIN refund_items ri ON ri.refund_id = r.id AND ri.deleted_at IS NULL
            JOIN orders o ON o.id = r.order_id AND o.deleted_at IS NULL
            LEFT JOIN shippings s ON s.order_id = o.id AND s.status = 'DELIVERED' AND s.deleted_at IS NULL
            WHERE r.seller_id = :sellerId
              AND r.status = 'COMPLETED'
              AND r.deleted_at IS NULL
              AND (o.status = 'DELIVERED' OR (o.status = 'REFUNDED' AND s.id IS NOT NULL))
              AND GREATEST(
                    r.completed_at,
                    CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END
                  ) >= :startDate
              AND GREATEST(
                    r.completed_at,
                    CASE WHEN o.status = 'DELIVERED' THEN o.updated_at ELSE s.updated_at END
                  ) < :endDate
            GROUP BY r.id, r.return_shipping_fee
            ORDER BY r.id
        """
    }
}
