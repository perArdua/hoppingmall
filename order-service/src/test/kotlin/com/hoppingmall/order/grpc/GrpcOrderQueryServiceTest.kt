package com.hoppingmall.order.grpc

import com.hoppingmall.order.internal.InternalOrderQueryService
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.enum.ShippingStatus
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
import org.mockito.Mockito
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

    @Mock
    private lateinit var internalOrderQueryService: InternalOrderQueryService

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

    @Test
    fun 주문의_주문상품_목록을_돌려준다() {
        val twoOfOne = OrderItem.create(
            orderId = ORDER_ID, sellerId = 1L, productId = 100L,
            productName = "테스트 상품", productPrice = BigDecimal("10000"), quantity = 2
        ).also { ReflectionTestUtils.setField(it, "id", ORDER_ITEM_ID) }
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(listOf(twoOfOne))

        val response = runBlocking {
            service.findOrderItemsByOrderId(OrderIdRequest.newBuilder().setOrderId(ORDER_ID).build())
        }

        val item = response.itemsList.single()
        assertThat(item.id).isEqualTo(ORDER_ITEM_ID)
        assertThat(item.orderId).isEqualTo(ORDER_ID)
        assertThat(item.sellerId).isEqualTo(1L)
        assertThat(item.productId).isEqualTo(100L)
        assertThat(item.productName).isEqualTo("테스트 상품")
        assertThat(BigDecimal(item.productPrice)).isEqualByComparingTo(BigDecimal("10000"))
        assertThat(item.quantity).isEqualTo(2)
        assertThat(BigDecimal(item.totalPrice)).isEqualByComparingTo(BigDecimal("20000"))
    }

    @Test
    fun 주문상품이_없는_주문은_빈_목록을_돌려준다() {
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(emptyList())

        val response = runBlocking {
            service.findOrderItemsByOrderId(OrderIdRequest.newBuilder().setOrderId(ORDER_ID).build())
        }

        assertThat(response.itemsList).isEmpty()
    }

    @Test
    fun 배송이_끝난_주문을_그_구매자가_물으면_배송_완료다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.DELIVERED)))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isTrue()
    }

    @Test
    fun 배송이_끝난_주문이라도_다른_구매자가_물으면_배송_완료가_아니다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        Mockito.lenient().`when`(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.DELIVERED)))

        assertThat(isDelivered(ORDER_ID, 99L)).isFalse()
    }

    @Test
    fun 주문이_없으면_배송_완료가_아니다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty())
        Mockito.lenient().`when`(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.DELIVERED)))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isFalse()
    }

    @Test
    fun 배송_정보가_없으면_배송_완료가_아니다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(emptyList())

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isFalse()
    }

    @Test
    fun 배송_중인_주문은_배송_완료가_아니다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.IN_TRANSIT)))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isFalse()
    }

    @Test
    fun 배송이_여럿이면_모두_도착해야_배송_완료다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID))
            .thenReturn(listOf(shipping(ShippingStatus.DELIVERED), shipping(ShippingStatus.IN_TRANSIT)))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isFalse()
    }

    @Test
    fun 보내지_않은_판매자의_상품이_남아_있으면_온_배송이_모두_도착했어도_배송_완료가_아니다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.DELIVERED, SELLER_ID)))
        Mockito.lenient().`when`(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(listOf(orderItem(), orderItem(OTHER_SELLER_ID)))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isFalse()
    }

    @Test
    fun 상품을_알려_주면_그_상품의_판매자의_배송만_본다() {
        givenShippings(shipping(ShippingStatus.DELIVERED, SELLER_ID), shipping(ShippingStatus.IN_TRANSIT, OTHER_SELLER_ID))

        assertThat(isItemDelivered(orderItem(SELLER_ID))).isTrue()
        assertThat(isItemDelivered(orderItem(OTHER_SELLER_ID))).isFalse()
    }

    @Test
    fun 판매자의_배송이_없으면_다른_판매자의_배송이_도착했어도_그_상품은_배송_완료가_아니다() {
        givenShippings(shipping(ShippingStatus.DELIVERED, SELLER_ID))

        assertThat(isItemDelivered(orderItem(OTHER_SELLER_ID))).isFalse()
    }

    @Test
    fun 판매자가_빈_배송은_주문의_모든_상품을_덮는다() {
        givenShippings(shipping(ShippingStatus.DELIVERED))
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(listOf(orderItem(SELLER_ID), orderItem(OTHER_SELLER_ID)))

        assertThat(isItemDelivered(orderItem(SELLER_ID))).isTrue()
        assertThat(isItemDelivered(orderItem(OTHER_SELLER_ID))).isTrue()
        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isTrue()
    }

    @Test
    fun 도착하지_않은_배송이나_배송이_없는_주문의_상품은_배송_완료가_아니다() {
        givenShippings(shipping(ShippingStatus.IN_TRANSIT))
        assertThat(isItemDelivered(orderItem())).isFalse()

        givenShippings()
        assertThat(isItemDelivered(orderItem())).isFalse()
    }

    @Test
    fun 다른_주문의_상품이나_없는_상품이면_배송_완료가_아니다() {
        givenShippings(shipping(ShippingStatus.DELIVERED))

        assertThat(isItemDelivered(orderItem(orderId = 11L))).isFalse()
        assertThat(isItemDelivered(null)).isFalse()
    }

    @Test
    fun 상품을_알려_줘도_다른_구매자가_물으면_배송_완료가_아니다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        Mockito.lenient().`when`(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.DELIVERED)))

        assertThat(isItemDelivered(orderItem(), buyerId = 99L)).isFalse()
    }

    @Test
    fun 모든_판매자의_배송이_도착하면_상품을_알려_주지_않아도_배송_완료다() {
        givenShippings(shipping(ShippingStatus.DELIVERED, SELLER_ID), shipping(ShippingStatus.DELIVERED, OTHER_SELLER_ID))
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(listOf(orderItem(SELLER_ID), orderItem(OTHER_SELLER_ID)))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isTrue()
    }

    @Test
    fun 판매자가_하나인_주문은_환불로_닫힌_뒤에도_배송이_도착했으면_배송_완료다() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(paidOrder().also { it.completeRefund() }))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping(ShippingStatus.DELIVERED, SELLER_ID)))
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(listOf(orderItem(), orderItem()))

        assertThat(isDelivered(ORDER_ID, BUYER_ID)).isTrue()
        assertThat(isItemDelivered(orderItem())).isTrue()
    }

    private fun givenShippings(vararg shippings: Shipping) {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order()))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(shippings.toList())
    }

    private fun isItemDelivered(item: OrderItem?, buyerId: Long = BUYER_ID): Boolean {
        Mockito.lenient().`when`(orderItemRepository.findById(ORDER_ITEM_ID)).thenReturn(Optional.ofNullable(item))
        return runBlocking {
            service.isDelivered(
                DeliveredCheckRequest.newBuilder().setOrderId(ORDER_ID).setBuyerId(buyerId).setOrderItemId(ORDER_ITEM_ID).build()
            )
        }.delivered
    }

    private fun isDelivered(orderId: Long, buyerId: Long): Boolean =
        runBlocking {
            service.isDelivered(DeliveredCheckRequest.newBuilder().setOrderId(orderId).setBuyerId(buyerId).build())
        }.delivered

    private fun shipping(status: ShippingStatus, sellerId: Long? = null): Shipping =
        Shipping.create(
            orderId = ORDER_ID, buyerId = BUYER_ID, carrierName = "CJ",
            trackingNumber = "1234", recipientName = "홍길동",
            recipientPhone = "010-0000-0000", recipientAddress = "서울", sellerId = sellerId
        ).also {
            it.updateStatus(ShippingStatus.IN_TRANSIT)
            if (status == ShippingStatus.DELIVERED) it.updateStatus(ShippingStatus.DELIVERED)
        }

    private fun request() = OrderItemIdRequest.newBuilder().setOrderItemId(ORDER_ITEM_ID).build()

    private fun orderItem(sellerId: Long = SELLER_ID, orderId: Long = ORDER_ID) = OrderItem.create(
        orderId = orderId, sellerId = sellerId, productId = 100L,
        productName = "테스트 상품", productPrice = BigDecimal("10000"), quantity = 1
    ).also { ReflectionTestUtils.setField(it, "id", ORDER_ITEM_ID) }

    private fun paidOrder() = order().also {
        it.updateStatus(OrderStatus.PAYING)
        it.updateStatus(OrderStatus.PAID)
    }

    private fun order() = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("10000"))
        .also { ReflectionTestUtils.setField(it, "id", ORDER_ID) }

    companion object {
        private const val ORDER_ITEM_ID = 1L
        private const val ORDER_ID = 10L
        private const val BUYER_ID = 7L
        private const val SELLER_ID = 1L
        private const val OTHER_SELLER_ID = 2L
    }
}
