package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.OrderShippingAddress
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.refund.domain.repository.CompletedRefundQuantityProjection
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingCreateRequest
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.confirmedStockWindow
import com.hoppingmall.order.support.stubTransactionManager
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.util.Optional

@DisplayName("판매자마다 자기 배송을 등록하고 움직이고 본다")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ShippingPerSellerTest {

    private val shippingRepository: ShippingRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val refundRepository: RefundRepository = mock()
    private val eventPublisher: TransactionalEventPublisher = mock()
    private val paymentQueryPort: PaymentQueryPort = mock()

    private val service = ShippingCommandServiceImpl(
        shippingRepository, orderRepository, orderItemRepository, refundRepository, eventPublisher, ObjectMapper(),
        paymentQueryPort, confirmedStockWindow(), stubTransactionManager()
    )
    private val queryService = ShippingQueryServiceImpl(shippingRepository, orderItemRepository, orderRepository, refundRepository)

    private lateinit var order: Order
    private val saved = mutableListOf<Shipping>()

    @BeforeEach
    fun setUp() {
        order = Order.create(
            buyerId = BUYER, totalAmount = BigDecimal("30000"),
            shippingAddress = OrderShippingAddress("홍길동", "010-1234-5678", "06236", "서울시 강남구", null, null)
        )
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenAnswer { saved.toList() }
        whenever(shippingRepository.save(any<Shipping>())).thenAnswer { add(it.arguments[0] as Shipping) }
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn("SUCCESS")
        givenItemsOf(SELLER_A, SELLER_B, SELLER_C)
    }

    @Test
    fun 다른_배송이_떠난_주문에서도_등록하고_시작하며_시작할_때마다_결제를_확인한다() {
        start(SELLER_A)

        start(SELLER_B)

        assertThat(saved.map { it.sellerId to it.status })
            .containsExactly(SELLER_A to ShippingStatus.IN_TRANSIT, SELLER_B to ShippingStatus.IN_TRANSIT)
        verify(paymentQueryPort, times(2)).findStatusAfterRunningChange(ORDER_ID)
    }

    @Test
    fun 다른_배송이_떠난_주문도_결제가_취소됐으면_시작을_거절한다() {
        start(SELLER_A)
        val shippingOfB = register(SELLER_B)
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn("CANCELLED")

        assertThat(codeOf { move(SELLER_B, shippingOfB, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP008")
    }

    @Test
    fun 판매자가_하나인_주문은_떠난_뒤에_등록할_수도_다시_시작할_수도_없고_결제도_묻지_않는다() {
        givenItemsOf(SELLER_A)
        val shipping = start(SELLER_A)

        assertThat(codeOf { register(SELLER_A) }).isEqualTo("ORD003")
        assertThat(codeOf { move(SELLER_A, shipping, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP003")
        verify(paymentQueryPort, times(1)).findStatusAfterRunningChange(ORDER_ID)
    }

    @Test
    fun 실패하거나_취소된_자기_배송은_다른_배송이_떠난_뒤에도_다시_등록한다() {
        val shippingOfA = start(SELLER_A)
        start(SELLER_B)
        move(SELLER_A, shippingOfA, ShippingStatus.FAILED)

        register(SELLER_A)

        assertThat(shippingOfA.status).isEqualTo(ShippingStatus.PREPARING)
        assertThat(shippingOfA.attempt).isEqualTo(2)
        assertThat(saved).hasSize(2)
        assertThat(codeOf { register(SELLER_A) }).isEqualTo("SHP002")
    }

    @Test
    fun 다른_판매자의_배송은_배송_번호로도_주문_번호로도_움직이거나_볼_수_없다() {
        val shippingOfA = register(SELLER_A)

        assertThat(codeOf { move(SELLER_B, shippingOfA, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP004")
        assertThat(codeOf { service.updateStatusByOrderAsSeller(SELLER_B, ORDER_ID, OrderStatus.SHIPPED) }).isEqualTo("SHP001")
        assertThat(codeOf { queryService.getShipping(shippingOfA.id!!, SELLER_B, false) }).isEqualTo("SHP004")
        assertThat(codeOf { queryService.getShippingByOrderId(ORDER_ID, SELLER_B, false) }).isEqualTo("SHP001")
        assertThat(codeOf { queryService.getShippingByOrderId(ORDER_ID, STRANGER, false) }).isEqualTo("SHP004")
        assertThat(shippingOfA.status).isEqualTo(ShippingStatus.PREPARING)
    }

    @Test
    fun 배송이_여럿이면_판매자는_자기_배송을_구매자는_가장_덜_간_배송을_받는다() {
        givenItemsOf(SELLER_A, SELLER_B)
        val shippingOfA = start(SELLER_A)
        val shippingOfB = register(SELLER_B)

        assertThat(queryService.getShippingByOrderId(ORDER_ID, SELLER_A, false).id).isEqualTo(shippingOfA.id)
        assertThat(queryService.getShippingByOrderId(ORDER_ID, SELLER_B, false).id).isEqualTo(shippingOfB.id)
        assertThat(queryService.getShippingByOrderId(ORDER_ID, BUYER, false).id).isEqualTo(shippingOfB.id)
        assertThat(queryService.getShippingByOrderId(ORDER_ID, ADMIN, true).id).isEqualTo(shippingOfB.id)
        listOf(shippingOfA, shippingOfB).forEach {
            assertThat(queryService.getShipping(it.id!!, BUYER, false).id).isEqualTo(it.id)
        }
    }

    @Test
    fun 등록하지_않은_판매자가_있으면_구매자에게_도착했다고_하지_않는다() {
        givenItemsOf(SELLER_A, SELLER_B)
        deliver(SELLER_A)

        assertThat(codeOf { queryService.getShippingByOrderId(ORDER_ID, BUYER, false) }).isEqualTo("SHP001")

        givenRefunded(SELLER_B)
        assertThat(queryService.getShippingByOrderId(ORDER_ID, BUYER, false).status).isEqualTo(ShippingStatus.DELIVERED)
    }

    @Test
    fun 판매자가_비어_있는_배송은_지금처럼_그_주문의_어느_판매자나_움직이고_보며_둘째_배송은_없다() {
        val wholeOrder = add(shipping(null))

        assertThat(codeOf { register(SELLER_B) }).isEqualTo("SHP002")
        move(SELLER_B, wholeOrder, ShippingStatus.IN_TRANSIT)
        assertThat(codeOf { register(SELLER_B) }).isEqualTo("ORD003")
        assertThat(queryService.getShipping(wholeOrder.id!!, SELLER_C, false).id).isEqualTo(wholeOrder.id)
        service.updateStatusByOrder(ADMIN, ORDER_ID, OrderStatus.DELIVERED, true)

        assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)
        assertThat(saved).containsExactly(wholeOrder)
        assertThat(contents()).containsExactly("상품이 배송 중입니다. 운송장번호: T-0", "배송이 완료되었습니다.")
    }

    @Test
    fun 판매자가_비어_있는_배송이_실패하면_새_배송이_아니라_그_배송을_다시_등록한다() {
        val wholeOrder = add(shipping(null))
        move(SELLER_A, wholeOrder, ShippingStatus.IN_TRANSIT)
        move(SELLER_A, wholeOrder, ShippingStatus.FAILED)
        assertThat(order.status).isEqualTo(OrderStatus.PAID)

        register(SELLER_B)
        service.updateShippingStatus(ADMIN, wholeOrder.id!!, ShippingStatusUpdateRequest(ShippingStatus.CANCELLED), true)
        service.createShipping(ADMIN, request(ADMIN), true)

        assertThat(saved).containsExactly(wholeOrder)
        assertThat(wholeOrder.sellerId).isNull()
        assertThat(wholeOrder.attempt).isEqualTo(3)
    }

    @Test
    fun 관리자는_판매자가_여럿인_주문에서_누구의_배송인지_적어야_한다() {
        assertThat(codeOf { service.createShipping(ADMIN, request(ADMIN), true) }).isEqualTo("SHP011")
        assertThat(codeOf { service.createShipping(ADMIN, request(ADMIN).copy(sellerId = STRANGER), true) }).isEqualTo("SHP012")
        service.createShipping(ADMIN, request(ADMIN).copy(sellerId = SELLER_B), true)
        assertThat(saved.single().sellerId).isEqualTo(SELLER_B)

        assertThat(codeOf { service.updateStatusByOrder(ADMIN, ORDER_ID, OrderStatus.SHIPPED, true) }).isEqualTo("SHP011")
        assertThat(codeOf { service.updateStatusByOrder(ADMIN, ORDER_ID, OrderStatus.SHIPPED, true, STRANGER) }).isEqualTo("SHP012")
        assertThat(codeOf { service.updateStatusByOrder(ADMIN, ORDER_ID, OrderStatus.SHIPPED, true, SELLER_A) }).isEqualTo("SHP001")
        val response = service.updateStatusByOrder(ADMIN, ORDER_ID, OrderStatus.SHIPPED, true, SELLER_B)
        assertThat(response.shippings!!.map { it.sellerId to it.status })
            .containsExactly(SELLER_A to null, SELLER_B to ShippingStatus.IN_TRANSIT, SELLER_C to null)
    }

    @Test
    fun 판매자가_보낸_판매자_값은_쓰지_않고_자기_배송을_등록한다() {
        service.createShipping(SELLER_A, request(SELLER_A).copy(sellerId = SELLER_B))

        assertThat(saved.single().sellerId).isEqualTo(SELLER_A)
    }

    @Test
    fun 상품이_모두_환불된_판매자는_등록도_시작도_할_수_없고_다른_판매자는_할_수_있다() {
        val shippingOfB = register(SELLER_B)
        givenRefunded(SELLER_B, SELLER_C)

        assertThat(codeOf { move(SELLER_B, shippingOfB, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP007")
        assertThat(codeOf { register(SELLER_C) }).isEqualTo("SHP007")
        start(SELLER_A)
        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
    }

    @Test
    fun 모두_도착해야_배송_완료가_되고_도착_시각은_마지막_배송의_것이다() {
        deliver(SELLER_A)
        deliver(SELLER_B)
        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
        assertThat(order.deliveredAt).isNull()

        val last = deliver(SELLER_C)

        assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)
        assertThat(order.deliveredAt).isNotNull().isEqualTo(last.deliveredAt)
    }

    @Test
    fun 실패는_가는_중이거나_도착한_다른_배송이_없을_때만_주문을_결제_완료로_돌린다() {
        val shippingOfA = start(SELLER_A)
        val shippingOfB = start(SELLER_B)

        move(SELLER_A, shippingOfA, ShippingStatus.FAILED)
        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
        move(SELLER_B, shippingOfB, ShippingStatus.FAILED)
        assertThat(order.status).isEqualTo(OrderStatus.PAID)
    }

    @Test
    fun 환불돼_기다리지_않던_배송이_나중에_도착하거나_실패해도_배송_완료_시각은_바뀌지_않는다() {
        givenItemsOf(SELLER_A, SELLER_B)
        listOf(ShippingStatus.DELIVERED, ShippingStatus.FAILED).forEach { end ->
            saved.clear()
            ReflectionTestUtils.setField(order, "status", OrderStatus.PAID)
            val shippingOfB = start(SELLER_B)
            givenRefunded(SELLER_B)
            val arrived = deliver(SELLER_A)
            assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)

            move(SELLER_B, shippingOfB, end)

            assertThat(shippingOfB.status).isEqualTo(end)
            assertThat(order.status).isEqualTo(OrderStatus.DELIVERED)
            assertThat(order.deliveredAt).isEqualTo(arrived.deliveredAt)
            givenRefunded()
        }
    }

    @Test
    fun 알림은_어느_상품인지와_아직_도착하지_않은_배송_수를_적고_마지막_배송에서만_끝났다고_한다() {
        givenRefunded(SELLER_C)
        deliver(SELLER_A)
        deliver(SELLER_B)

        assertThat(contents()).containsExactly(
            "상품-$SELLER_A 배송이 시작되었습니다. 운송장번호: T-$SELLER_A. 이 주문에서 아직 도착하지 않은 다른 배송이 1건 있습니다.",
            "상품-$SELLER_A 배송이 도착했습니다. 이 주문에서 아직 도착하지 않은 배송이 1건 남아 있습니다.",
            "상품-$SELLER_B 배송이 시작되었습니다. 운송장번호: T-$SELLER_B",
            "상품-$SELLER_B 배송이 완료되었습니다. 이 주문에 남은 배송은 없습니다."
        )
        assertThat(notifications().map { it["title"] }).containsExactly(
            "상품이 배송 시작되었습니다", "주문한 상품 일부가 도착했습니다", "상품이 배송 시작되었습니다", "배송이 완료되었습니다"
        )
        assertThat(notifications().map { it["eventId"] }).doesNotHaveDuplicates()
    }

    @Test
    fun 판매자가_하나인_주문의_알림은_지금과_같다() {
        givenItemsOf(SELLER_A)
        deliver(SELLER_A)

        assertThat(notifications().map { it["title"] to it["content"] }).containsExactly(
            "상품이 배송 시작되었습니다" to "상품이 배송 중입니다. 운송장번호: T-$SELLER_A",
            "배송이 완료되었습니다" to "배송이 완료되었습니다."
        )
        assertThat(order.deliveredAt).isNotNull().isEqualTo(saved.single().deliveredAt)
    }

    @Test
    fun 배송지는_자기_배송이_도착할_때까지_보이고_취소되거나_환불된_주문에서는_보이지_않는다() {
        givenItemsOf(SELLER_A, SELLER_B)
        val arrived = deliver(SELLER_A)
        val onTheWay = start(SELLER_B)

        assertThat(queryService.getShipping(arrived.id!!, SELLER_A, false).recipientAddress).isNull()
        assertThat(queryService.getShipping(onTheWay.id!!, SELLER_B, false).recipientAddress).isNotNull()
        ReflectionTestUtils.setField(order, "status", OrderStatus.DELIVERED)
        assertThat(queryService.getShipping(onTheWay.id!!, SELLER_B, false).recipientAddress).isNotNull()
        listOf(OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCELLED, OrderStatus.REFUNDED).forEach {
            ReflectionTestUtils.setField(order, "status", it)
            assertThat(queryService.getShipping(onTheWay.id!!, SELLER_B, false).recipientAddress).isNull()
        }
    }

    @Test
    fun 취소가_진행_중인_주문의_배송은_결제가_유효해도_시작하지_않는다() {
        val shippingOfA = register(SELLER_A)
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenAnswer {
            order.requestCancellation()
            "SUCCESS"
        }

        assertThat(codeOf { move(SELLER_A, shippingOfA, ShippingStatus.IN_TRANSIT) }).isEqualTo("ORD003")
        verify(eventPublisher, never()).publishEvent(any(), any(), any(), any(), any(), any())
    }

    private fun deliver(sellerId: Long): Shipping = start(sellerId).also { move(sellerId, it, ShippingStatus.DELIVERED) }

    private fun start(sellerId: Long): Shipping = register(sellerId).also { move(sellerId, it, ShippingStatus.IN_TRANSIT) }

    private fun register(sellerId: Long): Shipping {
        val id = service.createShipping(sellerId, request(sellerId)).id
        return saved.single { it.id == id }
    }

    private fun request(userId: Long) = ShippingCreateRequest(orderId = ORDER_ID, carrierName = "택배", trackingNumber = "T-$userId")

    private fun move(sellerId: Long, shipping: Shipping, status: ShippingStatus) {
        service.updateShippingStatus(sellerId, shipping.id!!, ShippingStatusUpdateRequest(status))
    }

    private fun codeOf(action: () -> Unit): String? =
        runCatching(action).exceptionOrNull()?.let { (it as? BusinessException)?.errorCode?.code ?: it.toString() }

    private fun contents() = notifications().map { it["content"] }

    private fun notifications(): List<Map<String, Any>> {
        val data = argumentCaptor<Map<String, Any>>()
        verify(eventPublisher, atLeast(1)).publishEvent(any(), any(), any(), data.capture(), any(), any())
        return data.allValues
    }

    private fun givenItemsOf(vararg sellerIds: Long) {
        val items = sellerIds.map { sellerId ->
            OrderItem.create(
                orderId = ORDER_ID, sellerId = sellerId, productId = sellerId, productName = "상품-$sellerId",
                productPrice = BigDecimal("10000"), quantity = 1
            ).also { ReflectionTestUtils.setField(it, "id", sellerId) }
        }
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(items)
        sellerIds.forEach { whenever(orderItemRepository.existsByOrderIdAndSellerId(ORDER_ID, it)).thenReturn(true) }
    }

    private fun givenRefunded(vararg sellerIds: Long) {
        whenever(refundRepository.findCompletedQuantities(ORDER_ID)).thenReturn(
            sellerIds.map {
                object : CompletedRefundQuantityProjection {
                    override val orderItemId = it
                    override val quantity = 1L
                }
            }
        )
    }

    private fun add(shipping: Shipping): Shipping {
        val id = nextShippingId++
        ReflectionTestUtils.setField(shipping, "id", id)
        whenever(shippingRepository.findOrderIdById(id)).thenReturn(ORDER_ID)
        whenever(shippingRepository.findById(id)).thenReturn(Optional.of(shipping))
        saved += shipping
        return shipping
    }

    private var nextShippingId = 100L

    private fun shipping(sellerId: Long?) = Shipping.create(
        orderId = ORDER_ID, buyerId = BUYER, carrierName = "택배", trackingNumber = "T-0",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시 강남구", sellerId = sellerId
    )

    companion object {
        private const val ORDER_ID = 10L
        private const val BUYER = 1L
        private const val SELLER_A = 5L
        private const val SELLER_B = 6L
        private const val SELLER_C = 7L
        private const val STRANGER = 88L
        private const val ADMIN = 99L
    }
}
