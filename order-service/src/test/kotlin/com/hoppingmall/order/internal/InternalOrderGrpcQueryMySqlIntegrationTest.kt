package com.hoppingmall.order.internal

import com.hoppingmall.order.grpc.GrpcOrderQueryService
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.SellerPeriodRequest
import com.hoppingmall.order.grpc.TerminalCheckRequest
import com.hoppingmall.order.grpc.orderItemResponse
import com.hoppingmall.order.grpc.orderSummaryResponse
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.RefundItem
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@DisplayName("주문·정산용 내부 조회 gRPC가 답하는 값 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InternalOrderGrpcQueryMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var grpc: GrpcOrderQueryService

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var refundItemRepository: RefundItemRepository

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM refund_items")
        jdbcTemplate.update("DELETE FROM refunds")
        jdbcTemplate.update("DELETE FROM shippings")
    }

    @Test
    fun 주문_요약은_저장된_주문의_값이다() {
        val savedId = order("DELIVERED", DAY.atTime(12, 0), totalAmount = BigDecimal("12345.5"))

        val overGrpc = runBlocking { grpc.getOrderSummary(OrderIdRequest.newBuilder().setOrderId(savedId).build()) }

        assertThat(overGrpc).isEqualTo(
            orderSummaryResponse {
                orderId = savedId
                buyerId = BUYER_ID
                totalAmount = "12345.50"
                status = "DELIVERED"
            }
        )
    }

    @Test
    fun 끝난_예약을_주고_그중_취소된_예약을_따로_준다() {
        val now = LocalDateTime.now()
        val cancelled = order("CANCELLED", now.minusDays(40))
        val refunded = order("REFUNDED", now.minusDays(40))
        val recentlyCancelled = order("CANCELLED", now.minusDays(29))
        val paid = order("PAID", now.minusDays(365))
        item(refunded, reservationId = "rsv-refunded")
        item(cancelled, reservationId = "rsv-cancelled")
        item(recentlyCancelled, reservationId = "rsv-recent")
        item(cancelled, reservationId = "rsv-shared")
        item(paid, reservationId = "rsv-shared")
        val asked = listOf("rsv-refunded", "rsv-unknown", "rsv-shared", "rsv-recent", "rsv-cancelled", "rsv-refunded")

        val overGrpc = runBlocking {
            grpc.checkOrdersTerminal(TerminalCheckRequest.newBuilder().addAllReservationIds(asked).build())
        }

        assertThat(overGrpc.terminalReservationIdsList).containsExactly("rsv-cancelled", "rsv-refunded")
        assertThat(overGrpc.cancelledReservationIdsList).containsExactly("rsv-cancelled")
    }

    @Test
    fun 배송_완료_항목은_하루_경계로_나뉘고_저장된_값_그대로다() {
        val delivered = BOUNDARY_TIMES.map { deliveredAt ->
            val savedOrderId = order("DELIVERED", appTime(deliveredAt))
            val savedItemId = item(savedOrderId, price = BigDecimal("1999.99"), quantity = 3)
            orderItemResponse {
                id = savedItemId
                orderId = savedOrderId
                sellerId = SELLER_USER_ID
                productId = 100L
                productName = "상품"
                productPrice = "1999.99"
                quantity = 3
                totalPrice = "5999.97"
            }
        }
        item(order("DELIVERED", appTime(DAY.atTime(12, 0))), sellerUserId = OTHER_SELLER_USER_ID)

        val overGrpcByDay = DAYS.associateWith { day ->
            runBlocking { grpc.findDeliveredItemsBySellerAndPeriod(periodRequest(day)) }.itemsList
        }

        assertThat(overGrpcByDay.getValue(DAY)).containsExactlyInAnyOrderElementsOf(delivered.take(2))
        assertThat(overGrpcByDay.getValue(NEXT_DAY)).containsExactlyInAnyOrderElementsOf(delivered.drop(2))
        assertThat((DAYS - DAY - NEXT_DAY).flatMap { overGrpcByDay.getValue(it) }).isEmpty()
    }

    @Test
    fun 완료_환불은_하루_경계로_나뉘고_id_순서와_차감할_금액으로_준다() {
        val orderId = order("DELIVERED", appTime(DAY.minusDays(3).atStartOfDay()))
        val itemId = item(orderId, price = BigDecimal("53000"), quantity = 4)
        val refundIds = BOUNDARY_TIMES.reversed().map { completedRefund(orderId, itemId, appTime(it)) }

        val overGrpcByDay = DAYS.associateWith { day ->
            runBlocking { grpc.findCompletedRefundsBySellerAndPeriod(periodRequest(day)) }.refundsList
        }

        assertThat(overGrpcByDay.getValue(DAY).map { it.refundId }).containsExactlyElementsOf(refundIds.drop(2))
        assertThat(overGrpcByDay.getValue(NEXT_DAY).map { it.refundId }).containsExactlyElementsOf(refundIds.take(2))
        assertThat((DAYS - DAY - NEXT_DAY).flatMap { overGrpcByDay.getValue(it) }).isEmpty()
        assertThat(overGrpcByDay.values.flatten()).allSatisfy {
            assertThat(BigDecimal(it.refundAmount)).isEqualByComparingTo("50000")
        }
    }

    private fun periodRequest(day: LocalDate) = SellerPeriodRequest.newBuilder()
        .setSellerUserId(SELLER_USER_ID)
        .setPeriodStart(day.atStartOfDay().format(DateTimeFormatter.ISO_DATE_TIME))
        .setPeriodEnd(day.plusDays(1).atStartOfDay().format(DateTimeFormatter.ISO_DATE_TIME))
        .build()

    private fun order(status: String, updatedAt: LocalDateTime, totalAmount: BigDecimal = BigDecimal("10000")): Long {
        val id = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = totalAmount)).id!!
        jdbcTemplate.update("UPDATE orders SET status = ?, updated_at = ? WHERE id = ?", status, updatedAt, id)
        return id
    }

    private fun item(
        orderId: Long,
        sellerUserId: Long = SELLER_USER_ID,
        price: BigDecimal = BigDecimal("10000"),
        quantity: Int = 1,
        reservationId: String? = null
    ): Long = orderItemRepository.saveAndFlush(
        OrderItem.create(
            orderId = orderId, sellerId = sellerUserId, productId = 100L,
            productName = "상품", productPrice = price, quantity = quantity, reservationId = reservationId
        )
    ).id!!

    private fun completedRefund(orderId: Long, itemId: Long, completedAt: LocalDateTime): Long {
        val refundId = refundRepository.saveAndFlush(
            Refund.create(
                orderId = orderId, paymentId = 900L, buyerId = BUYER_ID, sellerId = SELLER_USER_ID,
                reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
                refundAmount = BigDecimal("50000"), isFullRefund = false, returnShippingFee = BigDecimal("3000")
            )
        ).id!!
        refundItemRepository.saveAndFlush(
            RefundItem.create(
                refundId = refundId, orderItemId = itemId, productId = 100L,
                productName = "상품", productPrice = BigDecimal("53000"), quantity = 1
            )
        )
        jdbcTemplate.update("UPDATE refunds SET status = 'COMPLETED', completed_at = ? WHERE id = ?", completedAt, refundId)
        return refundId
    }

    private fun appTime(kst: LocalDateTime): LocalDateTime =
        kst.atZone(ZoneId.of("Asia/Seoul")).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()

    companion object {
        private const val SELLER_USER_ID = 842L
        private const val OTHER_SELLER_USER_ID = 843L
        private const val BUYER_ID = 3L
        private val DAY: LocalDate = LocalDate.of(2026, 11, 14)
        private val NEXT_DAY: LocalDate = DAY.plusDays(1)
        private val DAYS = listOf(DAY.minusDays(1), DAY, NEXT_DAY, NEXT_DAY.plusDays(1))
        private val BOUNDARY_TIMES = listOf(
            DAY.atStartOfDay(),
            DAY.atTime(23, 59, 59, 999_999_000),
            NEXT_DAY.atStartOfDay(),
            NEXT_DAY.atTime(23, 59, 59, 500_000_000)
        )
    }
}
