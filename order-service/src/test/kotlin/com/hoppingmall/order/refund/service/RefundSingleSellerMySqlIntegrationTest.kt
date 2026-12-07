package com.hoppingmall.order.refund.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.exception.RefundException
import com.hoppingmall.order.refund.exception.code.RefundErrorCode
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal

@DisplayName("한 환불은 한 판매자 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundSingleSellerMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM refund_items")
        jdbcTemplate.update("DELETE FROM refunds")
        jdbcTemplate.update("DELETE FROM shippings")
    }

    @Test
    fun 판매자가_다른_상품을_한_번에_환불_요청하면_RFD018로_거절하고_환불을_만들지_않는다() {
        val (orderId, itemIds) = saveOrder(SELLER_A to BigDecimal("10000"), SELLER_B to BigDecimal("20000"))

        assertThatThrownBy { refund(orderId, itemIds[0], itemIds[1]) }
            .isInstanceOfSatisfying(RefundException::class.java) {
                assertThat(it.errorCode).isEqualTo(RefundErrorCode.REFUND_MULTIPLE_SELLERS)
            }
        assertThat(refundCount(orderId)).isZero()
    }

    @Test
    fun 판매자마다_따로_요청하면_환불마다_그_상품의_판매자가_된다() {
        val (orderId, itemIds) = saveOrder(SELLER_A to BigDecimal("10000"), SELLER_B to BigDecimal("20000"))

        val first = refund(orderId, itemIds[0])
        val second = refund(orderId, itemIds[1])

        assertThat(first.sellerId).isEqualTo(SELLER_A)
        assertThat(second.sellerId).isEqualTo(SELLER_B)
        assertThat(second.isFullRefund).isTrue()
    }

    private fun refund(orderId: Long, vararg orderItemIds: Long) =
        refundCommandService.requestRefund(
            BUYER_ID,
            RefundCreateRequest(
                orderId = orderId,
                reason = RefundReason.CHANGE_OF_MIND,
                items = orderItemIds.map { RefundItemRequest(it, 1) }
            )
        )

    private fun saveOrder(vararg lines: Pair<Long, BigDecimal>): Pair<Long, List<Long>> {
        val totalAmount = lines.fold(BigDecimal.ZERO) { acc, (_, price) -> acc.add(price) }
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = totalAmount)).id!!
        val itemIds = lines.mapIndexed { index, (sellerId, price) ->
            orderItemRepository.saveAndFlush(
                OrderItem.create(
                    orderId = orderId, sellerId = sellerId, productId = 200L + index,
                    productName = "상품$index", productPrice = price, quantity = 1
                )
            ).id!!
        }
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        whenever(paymentQueryPort.findByOrderId(orderId)).thenReturn(
            PaymentInfo(
                id = PAYMENT_ID, orderId = orderId, amount = totalAmount,
                pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
            )
        )
        return orderId to itemIds
    }

    private fun refundCount(orderId: Long): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM refunds WHERE order_id = ?", Int::class.java, orderId)!!

    companion object {
        private const val BUYER_ID = 11L
        private const val SELLER_A = 5L
        private const val SELLER_B = 6L
        private const val PAYMENT_ID = 901L
    }
}
