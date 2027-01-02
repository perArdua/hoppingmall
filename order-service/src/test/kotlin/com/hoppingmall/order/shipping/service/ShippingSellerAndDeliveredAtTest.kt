package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingCreateRequest
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.shipping.exception.ShippingAlreadyExistsException
import com.hoppingmall.order.shipping.exception.ShippingNotFoundException
import com.hoppingmall.order.support.confirmedStockWindow
import com.hoppingmall.order.support.paidPaymentQueryPort
import com.hoppingmall.order.support.stubTransactionManager
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("배송에 적는 판매자와 도착 시각")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ShippingSellerAndDeliveredAtTest {

    private val shippingRepository: ShippingRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()

    private val service = ShippingCommandServiceImpl(
        shippingRepository, orderRepository, orderItemRepository, mock<RefundRepository>(), mock<TransactionalEventPublisher>(), ObjectMapper(),
        paidPaymentQueryPort(), confirmedStockWindow(), stubTransactionManager()
    )

    private lateinit var order: Order
    private val saved = mutableListOf<Shipping>()

    @BeforeEach
    fun setUp() {
        order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenAnswer { saved.toList() }
        whenever(shippingRepository.save(any<Shipping>())).thenAnswer { register(it.arguments[0] as Shipping) }
    }

    @Test
    fun 판매자가_하나인_주문에_판매자가_등록한_배송에는_그_판매자를_적는다() {
        givenSellers(SELLER_ID, SELLER_ID)

        service.createShipping(SELLER_ID, createRequest())

        assertThat(saved.single().sellerId).isEqualTo(SELLER_ID)
        assertThat(saved.single().deliveredAt).isNull()
    }

    @Test
    fun 판매자가_하나인_주문에_관리자가_등록한_배송에는_관리자가_아니라_그_판매자를_적는다() {
        givenSellers(SELLER_ID)

        service.createShipping(ADMIN_ID, createRequest(), isAdmin = true)

        assertThat(saved.single().sellerId).isEqualTo(SELLER_ID)
    }

    @Test
    fun 판매자가_여럿인_주문의_배송은_누가_등록하든_주문_전체를_덮으므로_판매자를_비워_둔다() {
        givenSellers(SELLER_ID, OTHER_SELLER_ID)

        service.createShipping(SELLER_ID, createRequest())
        assertThat(saved.single().sellerId).isNull()

        saved.clear()
        service.createShipping(ADMIN_ID, createRequest(), isAdmin = true)
        assertThat(saved.single().sellerId).isNull()
    }

    @Test
    fun 판매자가_여럿인_주문에_둘째_판매자가_배송을_등록하면_지금처럼_거절한다() {
        givenSellers(SELLER_ID, OTHER_SELLER_ID)
        service.createShipping(SELLER_ID, createRequest())

        assertThatThrownBy { service.createShipping(OTHER_SELLER_ID, createRequest()) }
            .isInstanceOf(ShippingAlreadyExistsException::class.java)
        assertThat(saved).hasSize(1)
    }

    @Test
    fun 다시_등록해도_배송에_적힌_판매자는_바뀌지_않는다() {
        givenSellers(SELLER_ID)
        listOf(SELLER_ID, null).forEach { recorded ->
            saved.clear()
            val shipping = register(shipping(recorded)).apply { updateStatus(ShippingStatus.CANCELLED) }

            service.createShipping(SELLER_ID, createRequest())

            assertThat(shipping.attempt).isEqualTo(2)
            assertThat(shipping.sellerId).isEqualTo(recorded)
            assertThat(shipping.deliveredAt).isNull()
        }
    }

    @Test
    fun 배송이_도착하면_주문의_도착_시각과_같은_값을_적는다() {
        givenSellers(SELLER_ID)
        val shipping = register(shipping(SELLER_ID))

        move(ShippingStatus.IN_TRANSIT)
        assertThat(shipping.deliveredAt).isNull()
        move(ShippingStatus.DELIVERED)

        assertThat(shipping.deliveredAt).isNotNull().isEqualTo(order.deliveredAt)
    }

    @Test
    fun 배송_중에_환불로_닫힌_주문의_배송은_도착한_시각을_적고_주문의_도착_시각은_비워_둔다() {
        givenSellers(SELLER_ID)
        val shipping = register(shipping(SELLER_ID))
        move(ShippingStatus.IN_TRANSIT)
        order.completeRefund()
        val before = LocalDateTime.now()

        move(ShippingStatus.DELIVERED)

        assertThat(shipping.deliveredAt).isBetween(before, LocalDateTime.now())
        assertThat(order.deliveredAt).isNull()
    }

    @Test
    fun 배송이_여럿이면_주문_상태_입구는_판매자의_배송만_움직이고_관리자에게는_고르지_않는다() {
        givenSellers(SELLER_ID, OTHER_SELLER_ID)
        val first = register(shipping(SELLER_ID))
        val second = register(shipping(OTHER_SELLER_ID))

        assertThatThrownBy { service.updateStatusByOrder(ADMIN_ID, ORDER_ID, OrderStatus.SHIPPED, true) }
            .isInstanceOf(ShippingNotFoundException::class.java)
        service.updateStatusByOrderAsSeller(OTHER_SELLER_ID, ORDER_ID, OrderStatus.SHIPPED)

        assertThat(first.status).isEqualTo(ShippingStatus.PREPARING)
        assertThat(second.status).isEqualTo(ShippingStatus.IN_TRANSIT)
    }

    private fun move(status: ShippingStatus) =
        service.updateShippingStatus(SELLER_ID, saved.single().id!!, ShippingStatusUpdateRequest(status = status))

    private fun givenSellers(vararg sellerIds: Long) {
        val items = sellerIds.mapIndexed { index, sellerId ->
            OrderItem.create(
                orderId = ORDER_ID, sellerId = sellerId, productId = 100L + index,
                productName = "상품$index", productPrice = BigDecimal("10000"), quantity = 1
            ).also { ReflectionTestUtils.setField(it, "id", 7L + index) }
        }
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(items)
        sellerIds.distinct().forEach { whenever(orderItemRepository.existsByOrderIdAndSellerId(ORDER_ID, it)).thenReturn(true) }
    }

    private fun register(shipping: Shipping): Shipping {
        val id = SHIPPING_ID + saved.size
        ReflectionTestUtils.setField(shipping, "id", id)
        whenever(shippingRepository.findOrderIdById(id)).thenReturn(ORDER_ID)
        whenever(shippingRepository.findById(id)).thenReturn(Optional.of(shipping))
        saved += shipping
        return shipping
    }

    private fun shipping(sellerId: Long?) = Shipping.create(
        orderId = ORDER_ID, buyerId = BUYER_ID, carrierName = "CJ대한통운", trackingNumber = "TRK-1",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시 강남구", sellerId = sellerId
    )

    private fun createRequest() = ShippingCreateRequest(
        orderId = ORDER_ID, carrierName = "한진택배", trackingNumber = "TRK-2",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시 강남구"
    )

    companion object {
        private const val ORDER_ID = 10L
        private const val SHIPPING_ID = 1L
        private const val BUYER_ID = 1L
        private const val SELLER_ID = 5L
        private const val OTHER_SELLER_ID = 6L
        private const val ADMIN_ID = 99L
    }
}
