package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.OrderShippingAddress
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.enum.ShippingStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.SliceImpl
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("주문 응답에 담는 판매자별 배송")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderShippingsResponseTest {

    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val stockConfirmationWindow: StockConfirmationWindow = mock()
    private val shippingRepository: ShippingRepository = mock()
    private val service = OrderQueryServiceImpl(orderRepository, orderItemRepository, stockConfirmationWindow, shippingRepository)

    private val items = listOf(item(1L, SELLER_A), item(2L, SELLER_B), item(3L, SELLER_A))

    @BeforeEach
    fun setUp() {
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(items)
        whenever(orderItemRepository.findByOrderIdIn(listOf(ORDER_ID))).thenReturn(items)
        listOf(SELLER_A, SELLER_B).forEach { seller ->
            whenever(orderItemRepository.findByOrderIdInAndSellerId(listOf(ORDER_ID), seller)).thenReturn(items.filter { it.sellerId == seller })
        }
        whenever(stockConfirmationWindow.orderIdsAwaitingConfirmation(any())).thenAnswer { call ->
            (call.arguments[0] as Collection<*>).map { (it as OrderItem).orderId }.toSet()
        }
    }

    @Test
    fun 구매자의_상세와_목록에는_판매자마다_상품과_배송이_있고_등록하지_않은_판매자도_있다() {
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.DELIVERED))

        val detail = service.getOrder(ORDER_ID, BUYER, false).shippings!!
        val listed = service.getMyOrders(BUYER, PageRequest.of(0, 20)).content.single().shippings

        assertThat(detail.map { it.sellerId to it.orderItemIds }).containsExactly(SELLER_A to listOf(1L, 3L), SELLER_B to listOf(2L))
        assertThat(detail[0].registered).isTrue()
        assertThat(detail[0].status).isEqualTo(ShippingStatus.DELIVERED)
        assertThat(detail[0].carrierName).isEqualTo("택배")
        assertThat(detail[0].trackingNumber).isEqualTo("T-$SELLER_A")
        assertThat(detail[0].deliveredAt).isEqualTo(ARRIVED_AT)
        assertThat(detail[1].registered).isFalse()
        assertThat(detail[1].status).isNull()
        assertThat(listed).isEqualTo(detail)
        verify(shippingRepository, times(1)).findAllByOrderIdInOrderById(any())
    }

    @Test
    fun 판매자가_비어_있는_배송은_모든_상품을_담은_한_건이다() {
        given(OrderStatus.SHIPPED, shipping(null, ShippingStatus.IN_TRANSIT))

        val only = service.getOrder(ORDER_ID, BUYER, false).shippings!!.single()

        assertThat(only.sellerId).isNull()
        assertThat(only.orderItemIds).containsExactly(1L, 2L, 3L)
        assertThat(only.status).isEqualTo(ShippingStatus.IN_TRANSIT)
    }

    @Test
    fun 판매자에게는_자기_배송의_번호와_상태만_준다() {
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.IN_TRANSIT))

        listOf(detail(SELLER_A), summary(SELLER_A)).forEach {
            assertThat(it.shippingId to it.shippingStatus).isEqualTo(SELLER_A to ShippingStatus.IN_TRANSIT)
        }
        listOf(detail(SELLER_B), summary(SELLER_B)).forEach { assertThat(it.shippingId to it.shippingStatus).isEqualTo(null to null) }
    }

    @Test
    fun 재고_확정을_기다린다는_표시는_다른_배송이_떠난_주문에서도_아직_보내지_않은_판매자에게만_있다() {
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.IN_TRANSIT))
        listOf(detail(SELLER_A), summary(SELLER_A)).forEach { assertThat(it.awaitingStockConfirmation).isFalse() }
        listOf(detail(SELLER_B), summary(SELLER_B)).forEach { assertThat(it.awaitingStockConfirmation).isTrue() }

        given(OrderStatus.SHIPPED, shipping(null, ShippingStatus.IN_TRANSIT))
        listOf(detail(SELLER_B), summary(SELLER_B)).forEach { assertThat(it.awaitingStockConfirmation).isFalse() }

        given(OrderStatus.PAID)
        listOf(detail(SELLER_A), summary(SELLER_B)).forEach { assertThat(it.awaitingStockConfirmation).isTrue() }
    }

    @Test
    fun 배송지는_주문이_아니라_자기_배송이_도착할_때까지_상세에_있다() {
        val arrived = shipping(SELLER_A, ShippingStatus.DELIVERED)
        given(OrderStatus.SHIPPED, arrived)
        assertThat(detail(SELLER_A).shippingAddress).isNull()
        assertThat(detail(SELLER_B).shippingAddress).isNotNull()

        given(OrderStatus.DELIVERED, arrived, shipping(SELLER_B, ShippingStatus.IN_TRANSIT))
        assertThat(detail(SELLER_B).shippingAddress).isNotNull()

        given(OrderStatus.DELIVERED, arrived)
        assertThat(detail(SELLER_B).shippingAddress).isNull()

        listOf(OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCELLED, OrderStatus.REFUNDED).forEach {
            given(it, shipping(SELLER_B, ShippingStatus.IN_TRANSIT))
            assertThat(detail(SELLER_B).shippingAddress).isNull()
        }
    }

    private fun detail(sellerId: Long) = service.getSellerOrder(ORDER_ID, sellerId)

    private fun summary(sellerId: Long) = service.getSellerOrders(sellerId, null, PageRequest.of(0, 20)).content.single()

    private fun given(status: OrderStatus, vararg shippings: Shipping) {
        val order = Order.create(
            buyerId = BUYER, totalAmount = BigDecimal("30000"),
            shippingAddress = OrderShippingAddress("홍길동", "010-1234-5678", "06236", "서울시 강남구", null, null)
        )
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        ReflectionTestUtils.setField(order, "status", status)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(orderRepository.findByBuyerId(eq(BUYER), any())).thenReturn(SliceImpl(listOf(order)))
        whenever(orderRepository.findSellerOrders(any(), any(), any())).thenReturn(SliceImpl(listOf(order)))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(shippings.toList())
        whenever(shippingRepository.findAllByOrderIdInOrderById(listOf(ORDER_ID))).thenReturn(shippings.toList())
    }

    private fun item(id: Long, sellerId: Long) = OrderItem.create(
        orderId = ORDER_ID, sellerId = sellerId, productId = id, productName = "상품-$id", productPrice = BigDecimal("10000"), quantity = 1
    ).also { ReflectionTestUtils.setField(it, "id", id) }

    private fun shipping(sellerId: Long?, status: ShippingStatus) = Shipping.create(
        orderId = ORDER_ID, buyerId = BUYER, carrierName = "택배", trackingNumber = "T-$sellerId",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시", sellerId = sellerId
    ).also {
        ReflectionTestUtils.setField(it, "id", sellerId ?: 9L)
        it.status = status
        if (status == ShippingStatus.DELIVERED) it.recordDelivery(ARRIVED_AT)
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val BUYER = 1L
        private const val SELLER_A = 5L
        private const val SELLER_B = 6L
        private val ARRIVED_AT = LocalDateTime.of(2027, 1, 2, 10, 30)
    }
}
