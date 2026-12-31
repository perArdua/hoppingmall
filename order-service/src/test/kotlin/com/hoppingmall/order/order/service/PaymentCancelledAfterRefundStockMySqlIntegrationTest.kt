package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.service.RefundCommandServiceImpl
import com.hoppingmall.order.refund.service.RefundEventPublisher
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.math.BigDecimal

@DisplayName("결제가 취소된 주문은 끝난 환불이 있어도 order가 주문 전체의 재고를 돌리는지 보는 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(RefundCommandServiceImpl::class, StockConfirmationWindow::class)
class PaymentCancelledAfterRefundStockMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @MockitoBean
    private lateinit var refundEventPublisher: RefundEventPublisher

    @Test
    fun 부분_환불이_끝난_주문의_결제가_취소되면_payment가_돌리지_않아도_주문_전체의_재고가_한_번_돌아온다() {
        val orderId = savePaidOrderWithConfirmedStock()
        val refund = refund(orderId, PRODUCT_A to 1)
        assertThat(refund.status).isEqualTo(RefundStatus.COMPLETED)
        assertThat(refund.isFullRefund).isFalse()

        repeat(2) { orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-$PAYMENT_ID")) }

        assertOrderReturnedEverythingAlone(orderId)
    }

    @Test
    fun 전체_환불이_끝난_주문의_결제가_취소되면_payment가_돌리지_않아도_주문_전체의_재고가_한_번_돌아온다() {
        val orderId = savePaidOrderWithConfirmedStock()
        val refund = refund(orderId, PRODUCT_A to 3, PRODUCT_B to 2)
        assertThat(refund.status).isEqualTo(RefundStatus.COMPLETED)
        assertThat(refund.isFullRefund).isTrue()

        repeat(2) { orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-$PAYMENT_ID")) }

        assertOrderReturnedEverythingAlone(orderId)
    }

    private fun assertOrderReturnedEverythingAlone(orderId: Long) {
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
        assertThat(productServer.reservationStatus(RESERVATION_A)).isEqualTo("CANCELLED")
        assertThat(productServer.reservationStatus(RESERVATION_B)).isEqualTo("CANCELLED")
        assertThat(productServer.received).noneMatch { "/increase" in it }
    }

    private fun savePaidOrderWithConfirmedStock(): Long {
        val orderId = saveOrder(
            OrderStatus.PAYING,
            OrderedItem(PRODUCT_A, 3, RESERVATION_A, "RESERVED"),
            OrderedItem(PRODUCT_B, 2, RESERVATION_B, "RESERVED")
        )
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, "tx-1447"))
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(productServer.reservationStatus(RESERVATION_A)).isEqualTo("CONFIRMED")
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER - 3)
        return orderId
    }

    private fun refund(orderId: Long, vararg quantities: Pair<Long, Int>): RefundResponse {
        whenever(paymentQueryPort.findByOrderId(orderId)).thenReturn(
            PaymentInfo(
                id = PAYMENT_ID, orderId = orderId, amount = BigDecimal("50000"),
                pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
            )
        )
        val itemIds = orderItemRepository.findByOrderId(orderId).associate { it.productId to it.id!! }
        return refundCommandService.requestRefund(
            BUYER_ID,
            RefundCreateRequest(
                orderId = orderId,
                reason = RefundReason.CHANGE_OF_MIND,
                items = quantities.map { (productId, quantity) -> RefundItemRequest(itemIds.getValue(productId), quantity) }
            )
        )
    }

    companion object {
        private const val RESERVATION_A = "reservation-1447-a"
        private const val RESERVATION_B = "reservation-1447-b"
    }
}
