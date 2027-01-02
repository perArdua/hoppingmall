package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal

@DisplayName("승인 대기 환불이 있는 주문의 사용자 취소 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderPendingRefundCancellationMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var orderCommandService: OrderCommandServiceImpl

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM refund_items")
        jdbcTemplate.update("DELETE FROM refunds")
    }

    @Test
    fun 기다리는_환불이_있는_주문을_구매자가_취소하면_신청을_모두_구매자가_주문_취소로_닫았다고_남긴다() {
        val orderId = savePaidOrder()
        savePendingRefund(orderId)
        savePendingRefund(orderId)
        val otherOrderId = savePaidOrder()
        savePendingRefund(otherOrderId)

        orderCommandService.cancelOrder(BUYER_ID, orderId)

        assertThat(orderStatus(orderId)).isEqualTo("CANCEL_REQUESTED")
        assertThat(refundRecords(orderId)).containsExactly("REJECTED/주문 취소/$BUYER_ID", "REJECTED/주문 취소/$BUYER_ID")
        assertThat(refundRecords(otherOrderId)).containsExactly("REQUESTED")
    }

    private fun savePaidOrder(): Long {
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("30000"))).id!!
        orderItemRepository.saveAndFlush(
            OrderItem.create(
                orderId = orderId, sellerId = SELLER_ID, productId = 100L,
                productName = "상품", productPrice = BigDecimal("10000"),
                quantity = 3, reservationId = "rsv-$orderId"
            )
        )
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        return orderId
    }

    private fun savePendingRefund(orderId: Long) {
        refundRepository.saveAndFlush(
            Refund.create(
                orderId = orderId, paymentId = 900L, buyerId = BUYER_ID, sellerId = SELLER_ID,
                reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
                refundAmount = BigDecimal("10000"), isFullRefund = false
            )
        )
    }

    private fun refundRecords(orderId: Long): List<String> = jdbcTemplate.queryForList(
        "SELECT CONCAT_WS('/', status, rejection_reason, approved_by) FROM refunds WHERE order_id = ? ORDER BY id", String::class.java, orderId
    )

    private fun orderStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    companion object {
        private const val BUYER_ID = 10L
        private const val SELLER_ID = 5L
    }
}
