package com.hoppingmall.order.grpc

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.util.Optional

@DisplayName("GrpcOrderQueryService")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class GrpcOrderQueryServiceTest {

    @Mock
    private lateinit var orderRepository: OrderRepository

    @Mock
    private lateinit var orderItemRepository: OrderItemRepository

    @Mock
    private lateinit var shippingRepository: ShippingRepository

    @InjectMocks
    private lateinit var service: GrpcOrderQueryService

    @Test
    fun 주문상품_단건_조회는_주문의_구매자_id를_함께_준다() {
        whenever(orderItemRepository.findById(ORDER_ITEM_ID)).thenReturn(Optional.of(orderItem()))
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))

        val response = runBlocking { service.findOrderItemById(request()) }

        assertThat(response.id).isEqualTo(ORDER_ITEM_ID)
        assertThat(response.orderId).isEqualTo(ORDER_ID)
        assertThat(response.productPrice).isEqualTo("10000")
        assertThat(response.buyerId).isEqualTo(BUYER_ID)
    }

    @Test
    fun 주문을_찾지_못하면_구매자_id를_비워_둔다() {
        whenever(orderItemRepository.findById(ORDER_ITEM_ID)).thenReturn(Optional.of(orderItem()))
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty())

        val response = runBlocking { service.findOrderItemById(request()) }

        assertThat(response.id).isEqualTo(ORDER_ITEM_ID)
        assertThat(response.buyerId).isZero()
    }

    @Test
    fun 주문상품이_없으면_NOT_FOUND다() {
        whenever(orderItemRepository.findById(ORDER_ITEM_ID)).thenReturn(Optional.empty())

        assertThatThrownBy { runBlocking { service.findOrderItemById(request()) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
            }
    }

    private fun request() = OrderItemIdRequest.newBuilder().setOrderItemId(ORDER_ITEM_ID).build()

    private fun orderItem() = OrderItem.create(
        orderId = ORDER_ID, sellerId = 1L, productId = 100L,
        productName = "테스트 상품", productPrice = BigDecimal("10000"), quantity = 1
    ).also { ReflectionTestUtils.setField(it, "id", ORDER_ITEM_ID) }

    private fun order() = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("10000"))
        .also { ReflectionTestUtils.setField(it, "id", ORDER_ID) }

    companion object {
        private const val ORDER_ITEM_ID = 1L
        private const val ORDER_ID = 10L
        private const val BUYER_ID = 7L
    }
}
