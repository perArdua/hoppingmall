package com.hoppingmall.order.refund.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.exception.RefundAccessDeniedException
import com.hoppingmall.order.refund.exception.RefundException
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.confirmedStockWindow
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.Optional

@DisplayName("환불의 결제 조회 순서와 결제 서비스 장애 응답")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundPaymentLookupTest {

    private val refundRepository: RefundRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val paymentQueryPort: PaymentQueryPort = mock()
    private val transactionTemplate: TransactionTemplate = mock()

    private val service = RefundCommandServiceImpl(
        refundRepository, mock<RefundItemRepository>(), orderRepository, mock<OrderItemRepository>(),
        paymentQueryPort, mock<ShippingRepository>(), mock<RefundEventPublisher>(), confirmedStockWindow(), transactionTemplate
    )

    private val request = RefundCreateRequest(
        orderId = ORDER_ID, reason = RefundReason.CHANGE_OF_MIND,
        items = listOf(RefundItemRequest(orderItemId = 1L, quantity = 1))
    )

    @Test
    fun 결제_서비스를_조회할_수_없으면_재시도할_수_있는_503_RFD017이다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order(BUYER_ID)))
        whenever(paymentQueryPort.findByOrderId(ORDER_ID)).thenThrow(unavailable())

        assertThatThrownBy { service.requestRefund(BUYER_ID, request) }
            .isInstanceOfSatisfying(RefundException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("RFD017")
                assertThat(it.errorCode.status).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            }
        verifyNoInteractions(transactionTemplate)
    }

    @Test
    fun 남의_주문이면_결제를_조회하지_않고_403이다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order(OTHER_BUYER_ID)))

        assertThatThrownBy { service.requestRefund(BUYER_ID, request) }
            .isInstanceOf(RefundAccessDeniedException::class.java)
        verifyNoInteractions(paymentQueryPort)
    }

    @Test
    fun 없는_주문이면_결제를_조회하지_않고_주문_없음이다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty())

        assertThatThrownBy { service.requestRefund(BUYER_ID, request) }
            .isInstanceOf(OrderNotFoundException::class.java)
        verifyNoInteractions(paymentQueryPort)
    }

    @Test
    fun 승인할_때_결제_서비스를_조회할_수_없으면_503_RFD017이다() {
        whenever(refundRepository.findById(REFUND_ID)).thenReturn(Optional.of(refund()))
        whenever(paymentQueryPort.findById(PAYMENT_ID)).thenThrow(unavailable())

        assertThatThrownBy { service.approveRefund(REFUND_ID, SELLER_ID) }
            .isInstanceOfSatisfying(RefundException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("RFD017")
            }
        verifyNoInteractions(transactionTemplate)
    }

    @Test
    fun 남의_환불을_승인하면_결제를_조회하지_않고_403이다() {
        whenever(refundRepository.findById(REFUND_ID)).thenReturn(Optional.of(refund()))

        assertThatThrownBy { service.approveRefund(REFUND_ID, OTHER_SELLER_ID) }
            .isInstanceOf(RefundAccessDeniedException::class.java)
        verify(paymentQueryPort, never()).findById(any())
    }

    private fun unavailable() = PaymentQueryUnavailableException("결제 조회 실패", RuntimeException("UNAVAILABLE"))

    private fun order(buyerId: Long): Order {
        val order = Order.create(buyerId = buyerId, totalAmount = BigDecimal("10000"))
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        return order
    }

    private fun refund(): Refund {
        val refund = Refund.create(
            orderId = ORDER_ID, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = SELLER_ID,
            reason = RefundReason.DEFECTIVE, reasonDetail = null,
            refundAmount = BigDecimal("10000"), isFullRefund = true
        )
        ReflectionTestUtils.setField(refund, "id", REFUND_ID)
        return refund
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val REFUND_ID = 1L
        private const val PAYMENT_ID = 20L
        private const val BUYER_ID = 1L
        private const val OTHER_BUYER_ID = 2L
        private const val SELLER_ID = 5L
        private const val OTHER_SELLER_ID = 6L
    }
}
