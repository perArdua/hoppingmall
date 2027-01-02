package com.hoppingmall.order.refund.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.RefundItem
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.domain.repository.RefundStatusQuantityProjection
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.confirmedStockWindow
import com.hoppingmall.order.support.stubTransactionManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("한 판매자의 상품이 모두 환불될 때의 주문과 배송")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundOfOneSellerShippingTest {

    private val refundRepository: RefundRepository = mock()
    private val refundItemRepository: RefundItemRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val paymentQueryPort: PaymentQueryPort = mock()
    private val shippingRepository: ShippingRepository = mock()

    private val service = RefundCommandServiceImpl(
        refundRepository, refundItemRepository, orderRepository, orderItemRepository, paymentQueryPort, shippingRepository,
        mock(), confirmedStockWindow(), TransactionTemplate(stubTransactionManager())
    )

    private val order = Order.create(buyerId = BUYER, totalAmount = BigDecimal("40000"))
        .also { ReflectionTestUtils.setField(it, "id", ORDER_ID) }

    @BeforeEach
    fun setUp() {
        givenItemsOf(SELLER_A, SELLER_B)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(refundRepository.save(any<Refund>())).thenAnswer { call ->
            (call.arguments[0] as Refund).also { ReflectionTestUtils.setField(it, "id", REFUND_ID) }
        }
        whenever(refundItemRepository.saveAll(any<List<RefundItem>>())).thenAnswer { call ->
            (call.arguments[0] as List<*>).onEach { ReflectionTestUtils.setField(it!!, "id", REFUND_ID) }
        }
        val payment = PaymentInfo(
            id = 20L, orderId = ORDER_ID, amount = BigDecimal("40000"), pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
        )
        whenever(paymentQueryPort.findByOrderId(ORDER_ID)).thenReturn(payment)
        whenever(paymentQueryPort.findById(20L)).thenReturn(payment)
    }

    @Test
    fun 바로_끝난_환불로_남은_판매자가_모두_도착했으면_이미_도착한_시각으로_배송_완료가_된다() {
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT))

        request(SELLER_B, 2)

        assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)
        assertThat(order.deliveredAt).isEqualTo(ARRIVED_AT)
    }

    @Test
    fun 승인된_환불로_남은_판매자가_모두_도착했으면_배송_완료가_된다() {
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT), shipping(SELLER_B, ShippingStatus.IN_TRANSIT))

        approve(SELLER_B, 2)

        assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)
        assertThat(order.deliveredAt).isEqualTo(ARRIVED_AT)
    }

    @Test
    fun 앞서_끝난_환불과_합쳐_모두_환불돼도_같고_일부만_끝났으면_주문은_그대로다() {
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT))

        request(SELLER_B, 1)
        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)

        givenRefunding(SELLER_B, 1, RefundStatus.COMPLETED)
        request(SELLER_B, 1)
        assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)
    }

    @Test
    fun 답을_기다리는_환불로는_주문도_배송도_바뀌지_않는다() {
        val preparing = shipping(SELLER_B, ShippingStatus.PREPARING)
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT), preparing)

        request(SELLER_B, 2, RefundReason.DEFECTIVE)

        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
        assertThat(preparing.status).isEqualTo(ShippingStatus.PREPARING)
    }

    @Test
    fun 다른_상품의_환불이_아직_답을_기다리면_그_판매자의_배송을_계속_기다린다() {
        givenItemsOf(SELLER_A, SELLER_B, SELLER_B)
        val preparing = shipping(SELLER_B, ShippingStatus.PREPARING)
        given(OrderStatus.SHIPPED, shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT), preparing)
        givenRefunding(SECOND_ITEM_OF_B, 2, RefundStatus.REQUESTED)

        request(SELLER_B, 2)

        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
        assertThat(preparing.status).isEqualTo(ShippingStatus.PREPARING)
    }

    @Test
    fun 모두_환불된_판매자의_준비_중_배송만_취소된다() {
        val shippingOfA = shipping(SELLER_A, ShippingStatus.PREPARING)
        val shippingOfB = shipping(SELLER_B, ShippingStatus.PREPARING)
        given(OrderStatus.PAID, shippingOfA, shippingOfB)

        request(SELLER_B, 1)
        assertThat(shippingOfB.status).isEqualTo(ShippingStatus.PREPARING)
        givenRefunding(SELLER_B, 1, RefundStatus.COMPLETED)
        request(SELLER_B, 1)

        assertThat(shippingOfB.status).isEqualTo(ShippingStatus.CANCELLED)
        assertThat(shippingOfA.status).isEqualTo(ShippingStatus.PREPARING)
        assertThat(order.status).isEqualTo(OrderStatus.PAID)
    }

    @Test
    fun 판매자가_비어_있는_배송은_한_판매자의_환불로_취소되지_않는다() {
        val wholeOrder = shipping(null, ShippingStatus.PREPARING)
        given(OrderStatus.PAID, wholeOrder)

        request(SELLER_B, 2)

        assertThat(wholeOrder.status).isEqualTo(ShippingStatus.PREPARING)
    }

    @Test
    fun 판매자가_하나인_주문의_준비_중_배송은_지금처럼_주문을_닫을_때까지_그대로다() {
        givenItemsOf(SELLER_A)
        val preparing = shipping(SELLER_A, ShippingStatus.PREPARING)
        given(OrderStatus.PAID, preparing)

        request(SELLER_A, 2)

        assertThat(preparing.status).isEqualTo(ShippingStatus.PREPARING)
        assertThat(order.status).isEqualTo(OrderStatus.PAID)
    }

    @Test
    fun 배송_기록이_없는_옛_주문은_환불이_끝나도_배송_중으로_남는다() {
        given(OrderStatus.SHIPPED)

        request(SELLER_B, 2)

        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
    }

    private fun request(sellerId: Long, quantity: Int, reason: RefundReason = RefundReason.CHANGE_OF_MIND) {
        service.requestRefund(
            BUYER, RefundCreateRequest(orderId = ORDER_ID, reason = reason, items = listOf(RefundItemRequest(sellerId, quantity)))
        )
    }

    private fun approve(sellerId: Long, quantity: Int) {
        val refund = Refund.create(
            orderId = ORDER_ID, paymentId = 20L, buyerId = BUYER, sellerId = sellerId, reason = RefundReason.DEFECTIVE, reasonDetail = null,
            refundAmount = BigDecimal("20000"), isFullRefund = false
        ).also { ReflectionTestUtils.setField(it, "id", REFUND_ID) }
        val item = RefundItem.create(
            refundId = REFUND_ID, orderItemId = sellerId, productId = sellerId, productName = "상품",
            productPrice = BigDecimal("10000"), quantity = quantity
        ).also { ReflectionTestUtils.setField(it, "id", REFUND_ID) }
        whenever(refundRepository.findById(REFUND_ID)).thenReturn(Optional.of(refund))
        whenever(refundItemRepository.findByRefundId(REFUND_ID)).thenReturn(listOf(item))
        service.approveRefund(REFUND_ID, sellerId)
    }

    private fun given(status: OrderStatus, vararg shippings: Shipping) {
        ReflectionTestUtils.setField(order, "status", status)
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(shippings.toList())
    }

    private fun givenItemsOf(vararg sellerIds: Long) {
        val items = sellerIds.mapIndexed { index, sellerId ->
            OrderItem.create(
                orderId = ORDER_ID, sellerId = sellerId, productId = sellerId, productName = "상품-$sellerId",
                productPrice = BigDecimal("10000"), quantity = 2
            ).also { ReflectionTestUtils.setField(it, "id", if (index < 2) sellerId else SECOND_ITEM_OF_B) }
        }
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(items)
    }

    private fun givenRefunding(itemId: Long, refunded: Long, refundStatus: RefundStatus) {
        whenever(refundItemRepository.findRefundQuantitiesByStatus(ORDER_ID)).thenReturn(
            listOf(object : RefundStatusQuantityProjection {
                override val orderItemId = itemId
                override val status = refundStatus.name
                override val quantity = refunded
            })
        )
    }

    private fun shipping(sellerId: Long?, status: ShippingStatus, deliveredAt: LocalDateTime? = null) = Shipping.create(
        orderId = ORDER_ID, buyerId = BUYER, carrierName = "택배", trackingNumber = "T-1",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시", sellerId = sellerId
    ).also {
        it.status = status
        deliveredAt?.let { at -> it.recordDelivery(at) }
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val REFUND_ID = 30L
        private const val BUYER = 1L
        private const val SELLER_A = 5L
        private const val SELLER_B = 6L
        private const val SECOND_ITEM_OF_B = 7L
        private val ARRIVED_AT = LocalDateTime.of(2027, 1, 2, 10, 30)
    }
}
