package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.order.exception.OrderPartiallyShippedException
import com.hoppingmall.order.support.stubTransactionManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.Optional

@DisplayName("판매자 일부가 이미 보낸 주문의 전체 취소")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderCancelAfterPartShippedTest {

    private val orderRepository: OrderRepository = mock()
    private val cancellation = OrderCancellation(
        orderRepository, mock(), mock(), mock(), mock(), mock(), mock(), TransactionTemplate(stubTransactionManager()), mock()
    )

    @Test
    fun 판매자별로_보내는_주문이면_아직_보내지_않은_상품은_환불하라고_알린다() {
        given(OrderStatus.SHIPPED, isShippedPerSeller = true)

        val refusal = catchThrowable { cancellation.cancelOrder(BUYER_ID, ORDER_ID) } as OrderPartiallyShippedException

        assertThat(refusal.errorCode.code).isEqualTo("ORD018")
        assertThat(refusal.errorCode.status).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(refusal.errorCode.message).contains("보내지 않은 상품은 환불")
    }

    @Test
    fun 한꺼번에_보내는_주문이나_모두_도착한_주문은_지금과_같은_이유로_거절한다() {
        listOf(OrderStatus.SHIPPED to false, OrderStatus.DELIVERED to true).forEach { (status, isShippedPerSeller) ->
            given(status, isShippedPerSeller)

            assertThat(catchThrowable { cancellation.cancelOrder(BUYER_ID, ORDER_ID) }).isInstanceOf(OrderInvalidStatusException::class.java)
        }
    }

    @Test
    fun 취소를_시작한_뒤_배송이_먼저_떠났어도_같은_이유를_알린다() {
        given(OrderStatus.SHIPPED, isShippedPerSeller = true)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order(OrderStatus.PAID)), Optional.of(order(OrderStatus.SHIPPED)))

        assertThat(catchThrowable { cancellation.cancelOrder(BUYER_ID, ORDER_ID) }).isInstanceOf(OrderPartiallyShippedException::class.java)
    }

    private fun given(status: OrderStatus, isShippedPerSeller: Boolean) {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order(status)))
        whenever(orderRepository.isShippedPerSeller(ORDER_ID)).thenReturn(isShippedPerSeller)
    }

    private fun order(status: OrderStatus) = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("30000")).also {
        ReflectionTestUtils.setField(it, "id", ORDER_ID)
        ReflectionTestUtils.setField(it, "status", status)
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val BUYER_ID = 1L
    }
}
