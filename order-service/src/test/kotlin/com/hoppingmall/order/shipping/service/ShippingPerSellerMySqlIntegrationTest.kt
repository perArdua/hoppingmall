package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.internal.InternalOrderCloseService
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.request.ShippingAddressRequest
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.service.OrderCommandServiceImpl
import com.hoppingmall.order.order.service.OrderQueryServiceImpl
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.service.RefundCommandServiceImpl
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingCreateRequest
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import com.hoppingmall.order.support.SeveralShippingsPerOrder
import com.hoppingmall.order.support.confirmedStockWindow
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.AutowireCapableBeanFactory
import org.springframework.data.domain.PageRequest
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@DisplayName("판매자가 여럿인 주문의 판매자별 배송 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ShippingPerSellerMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var beanFactory: AutowireCapableBeanFactory

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var orderCommandService: OrderCommandServiceImpl

    @Autowired
    private lateinit var internalOrderCloseService: InternalOrderCloseService

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private lateinit var shippingCommandService: ShippingCommandServiceImpl

    private val shippingQueryService by lazy {
        ShippingQueryServiceImpl(shippingRepository, orderItemRepository, orderRepository, refundRepository)
    }

    private val orderQueryService by lazy { OrderQueryServiceImpl(orderRepository, orderItemRepository, confirmedStockWindow(), shippingRepository) }

    private var orderId = 0L

    @BeforeEach
    fun setUp() {
        listOf("refund_items", "refunds", "shippings").forEach { jdbcTemplate.update("DELETE FROM $it") }
        shippingCommandService = beanFactory.initializeBean(
            ShippingCommandServiceImpl(
                shippingRepository, orderRepository, orderItemRepository, refundRepository, transactionalEventPublisher, ObjectMapper(),
                paymentQueryPort, confirmedStockWindow(), transactionManager
            ),
            "shippingCommandService"
        ) as ShippingCommandServiceImpl
        orderId = savePaidOrder()
    }

    @Test
    fun 첫_판매자가_보내기_전에_둘째_판매자도_배송을_등록한다() = severalShippings {
        register(SELLER_A)
        register(SELLER_B)

        assertThat(shippings()).containsExactly("$SELLER_A:PREPARING", "$SELLER_B:PREPARING")
        assertThat(orderStatus()).isEqualTo("PAID")
    }

    @Test
    fun 첫_판매자가_보낸_뒤에도_둘째_판매자가_배송을_등록한다() = severalShippings {
        move(SELLER_A, register(SELLER_A), ShippingStatus.IN_TRANSIT)
        register(SELLER_B)

        assertThat(shippings()).containsExactly("$SELLER_A:IN_TRANSIT", "$SELLER_B:PREPARING")
    }

    @Test
    fun 첫_배송이_떠난_주문에서_둘째_배송도_시작한다() = severalShippings {
        move(SELLER_A, register(SELLER_A), ShippingStatus.IN_TRANSIT)
        move(SELLER_B, register(SELLER_B), ShippingStatus.IN_TRANSIT)

        assertThat(shippings()).containsExactly("$SELLER_A:IN_TRANSIT", "$SELLER_B:IN_TRANSIT")
        assertThat(orderStatus()).isEqualTo("SHIPPED")
    }

    @Test
    fun 둘째_판매자가_보내지_않았으면_첫_배송이_도착해도_주문은_배송_완료가_아니다() = severalShippings {
        deliver(SELLER_A)

        assertThat(orderStatus()).isEqualTo("SHIPPED")
        assertThat(orderDeliveredAt()).isNull()
    }

    @Test
    fun 모든_판매자의_배송이_도착하면_주문이_배송_완료가_되고_도착_시각은_마지막_도착이다() = severalShippings {
        deliver(SELLER_A)
        deliver(SELLER_B)

        assertThat(orderStatus()).isEqualTo("DELIVERED")
        assertThat(orderDeliveredAt()).isNotNull().isEqualTo(shippingDeliveredAt(SELLER_B))
    }

    @Test
    fun 남은_판매자의_상품이_모두_환불되면_주문이_배송_완료가_되고_도착_시각은_이미_도착한_배송의_것이다() = severalShippings {
        deliver(SELLER_A)
        jdbcTemplate.update("UPDATE shippings SET delivered_at = ? WHERE order_id = ?", ARRIVED_AT, orderId)
        assertThat(orderStatus()).isEqualTo("SHIPPED")

        refundAllOf(SELLER_B)

        assertThat(orderStatus()).isEqualTo("DELIVERED")
        assertThat(orderDeliveredAt()).isEqualTo(ARRIVED_AT)
    }

    @Test
    fun 다른_판매자의_배송은_움직일_수도_볼_수도_없다() = severalShippings {
        val shippingOfA = register(SELLER_A)

        assertThat(codeOf { move(SELLER_B, shippingOfA, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP004")
        assertThat(codeOf { shippingCommandService.updateStatusByOrderAsSeller(SELLER_B, orderId, OrderStatus.SHIPPED) }).isEqualTo("SHP001")
        assertThat(codeOf { shippingQueryService.getShipping(shippingOfA, SELLER_B, false) }).isEqualTo("SHP004")
        assertThat(codeOf { shippingQueryService.getShippingByOrderId(orderId, SELLER_B, false) }).isEqualTo("SHP001")
        assertThat(shippings()).containsExactly("$SELLER_A:PREPARING")
    }

    @Test
    fun 상품이_모두_환불된_판매자는_배송을_등록할_수_없다() = severalShippings {
        refundAllOf(SELLER_B)

        assertThat(codeOf { register(SELLER_B) }).isEqualTo("SHP007")
        assertThat(shippings()).isEmpty()
    }

    @Test
    fun 판매자의_상품이_모두_환불되면_그_판매자의_준비_중_배송만_취소된다() = severalShippings {
        register(SELLER_A)
        register(SELLER_B)

        refundAllOf(SELLER_B)

        assertThat(shippings()).containsExactly("$SELLER_A:PREPARING", "$SELLER_B:CANCELLED")
        assertThat(codeOf { register(SELLER_B) }).isEqualTo("SHP007")
    }

    @Test
    fun 배송에_실패해도_다른_배송이_가는_중이면_주문은_배송_중으로_남는다() = severalShippings {
        val shippingOfA = register(SELLER_A)
        move(SELLER_A, shippingOfA, ShippingStatus.IN_TRANSIT)
        move(SELLER_B, register(SELLER_B), ShippingStatus.IN_TRANSIT)

        move(SELLER_A, shippingOfA, ShippingStatus.FAILED)

        assertThat(orderStatus()).isEqualTo("SHIPPED")
    }

    @Test
    fun 배송지는_다른_판매자의_배송이_아니라_자기_배송이_도착할_때까지_보인다() = severalShippings {
        deliver(SELLER_A)
        val shippingOfB = register(SELLER_B)
        move(SELLER_B, shippingOfB, ShippingStatus.IN_TRANSIT)

        assertThat(orderQueryService.getSellerOrder(orderId, SELLER_B).shippingAddress).isNotNull()
        assertThat(shippingQueryService.getShipping(shippingOfB, SELLER_B, false).recipientAddress).isNotNull()
        assertThat(orderQueryService.getSellerOrder(orderId, SELLER_A).shippingAddress).isNull()
        assertThat(shippingQueryService.getShippingByOrderId(orderId, SELLER_A, false).recipientAddress).isNull()
    }

    @Test
    fun 첫_배송이_도착하면_어느_상품인지와_남은_배송_수를_알리고_마지막_배송에서만_배송_완료라고_알린다() = severalShippings {
        deliver(SELLER_A)
        deliver(SELLER_B)

        val delivered = notifications("SHIPPING_DELIVERED")
        assertThat(delivered).hasSize(2)
        assertThat(delivered[0]["title"]).isNotEqualTo("배송이 완료되었습니다")
        assertThat(delivered[0]["content"].toString()).contains("상품-$SELLER_A").contains("1건").doesNotContain("상품-$SELLER_B")
        assertThat(delivered[1]["title"]).isEqualTo("배송이 완료되었습니다")
        assertThat(delivered[1]["content"].toString()).contains("상품-$SELLER_B")
        assertThat(delivered.map { it["eventId"] }).doesNotHaveDuplicates()
    }

    @Test
    fun 두_배송이_같은_순간에_도착해도_한쪽만_마지막이고_주문은_배송_완료가_된다() = severalShippings {
        val started = listOf(SELLER_A, SELLER_B).map { seller -> seller to register(seller).also { move(seller, it, ShippingStatus.IN_TRANSIT) } }
        val ready = CountDownLatch(2)

        started.map { (seller, shippingId) ->
            executor.submit {
                ready.countDown()
                ready.await(10, TimeUnit.SECONDS)
                move(seller, shippingId, ShippingStatus.DELIVERED)
            }
        }.forEach { it.get(20, TimeUnit.SECONDS) }

        assertThat(orderStatus()).isEqualTo("DELIVERED")
        assertThat(orderDeliveredAt()).isEqualTo(listOf(SELLER_A, SELLER_B).mapNotNull(::shippingDeliveredAt).max())
        assertThat(notifications("SHIPPING_DELIVERED").map { it["title"] })
            .containsExactlyInAnyOrder("주문한 상품 일부가 도착했습니다", "배송이 완료되었습니다")
    }

    @Test
    fun 판매자가_비어_있는_배송이_있는_주문에는_판매자의_배송이_나란히_생기지_않는다() = severalShippings {
        saveWholeOrderShipping("PREPARING")
        listOf(SELLER_A, SELLER_B).forEach { assertThat(codeOf { register(it) }).isEqualTo("SHP002") }

        jdbcTemplate.update("UPDATE shippings SET status = 'FAILED' WHERE order_id = ?", orderId)
        register(SELLER_B)

        assertThat(shippings()).containsExactly("주문 전체:PREPARING")
    }

    @Test
    fun 판매자가_비어_있는_배송은_한_판매자가_환불돼도_남고_주문이_닫힐_때_취소된다() = severalShippings {
        saveWholeOrderShipping("PREPARING")

        refundAllOf(SELLER_B)
        assertThat(shippings()).containsExactly("주문 전체:PREPARING")
        refundAllOf(SELLER_A)
        internalOrderCloseService.close(orderId)

        assertThat(shippings()).containsExactly("주문 전체:CANCELLED")
        assertThat(orderStatus()).isEqualTo("REFUNDED")
    }

    @Test
    fun 답을_기다리는_환불은_판매자의_배송을_막지_않고_끝난_환불만_막는다() = severalShippings {
        val refundId = requestRefundOf(SELLER_B, RefundReason.DEFECTIVE).id
        val shippingOfB = register(SELLER_B)

        refundCommandService.approveRefund(refundId, SELLER_B)

        assertThat(shippings()).containsExactly("$SELLER_B:CANCELLED")
        assertThat(codeOf { move(SELLER_B, shippingOfB, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP003")
        assertThat(codeOf { register(SELLER_B) }).isEqualTo("SHP007")
    }

    @Test
    fun 한_판매자라도_보냈으면_주문_전체는_취소할_수_없고_남은_상품은_환불하라고_알린다() = severalShippings {
        move(SELLER_A, register(SELLER_A), ShippingStatus.IN_TRANSIT)
        assertThat(codeOf { orderCommandService.cancelOrder(BUYER_ID, orderId) }).isEqualTo("ORD018")

        jdbcTemplate.update("UPDATE shippings SET seller_id = NULL WHERE order_id = ?", orderId)
        assertThat(codeOf { orderCommandService.cancelOrder(BUYER_ID, orderId) }).isEqualTo("ORD003")

        jdbcTemplate.update("UPDATE shippings SET seller_id = ? WHERE order_id = ?", SELLER_A, orderId)
        jdbcTemplate.update("UPDATE order_items SET seller_id = ? WHERE order_id = ?", SELLER_A, orderId)
        assertThat(codeOf { orderCommandService.cancelOrder(BUYER_ID, orderId) }).isEqualTo("ORD003")
    }

    @Test
    fun 구매자의_주문_상세와_목록은_판매자마다_배송을_보인다() = severalShippings {
        move(SELLER_A, register(SELLER_A), ShippingStatus.IN_TRANSIT)

        val detail = orderQueryService.getOrder(orderId, BUYER_ID).shippings!!
        val listed = orderQueryService.getMyOrders(BUYER_ID, PageRequest.of(0, 50)).content.single { it.id == orderId }.shippings

        assertThat(detail.map { it.sellerId to it.status }).containsExactlyInAnyOrder(SELLER_A to ShippingStatus.IN_TRANSIT, SELLER_B to null)
        assertThat(listed).containsExactlyInAnyOrderElementsOf(detail)
    }

    private fun severalShippings(block: () -> Unit) = SeveralShippingsPerOrder.allow(jdbcTemplate, block)

    private fun deliver(sellerId: Long) {
        val shippingId = register(sellerId)
        move(sellerId, shippingId, ShippingStatus.IN_TRANSIT)
        move(sellerId, shippingId, ShippingStatus.DELIVERED)
    }

    private fun register(sellerId: Long): Long = shippingCommandService.createShipping(
        sellerId, ShippingCreateRequest(orderId = orderId, carrierName = "택배", trackingNumber = "T-$sellerId")
    ).id

    private fun move(sellerId: Long, shippingId: Long, status: ShippingStatus) {
        shippingCommandService.updateShippingStatus(sellerId, shippingId, ShippingStatusUpdateRequest(status))
    }

    private fun saveWholeOrderShipping(status: String) {
        shippingRepository.saveAndFlush(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-0",
                recipientName = "받는 사람", recipientPhone = "010-1234-5678", recipientAddress = "서울시 강남구"
            )
        )
        jdbcTemplate.update("UPDATE shippings SET status = ? WHERE order_id = ?", status, orderId)
    }

    private fun requestRefundOf(sellerId: Long, reason: RefundReason): RefundResponse {
        val item = orderItemRepository.findByOrderId(orderId).single { it.sellerId == sellerId }
        return refundCommandService.requestRefund(
            BUYER_ID, RefundCreateRequest(orderId = orderId, reason = reason, items = listOf(RefundItemRequest(item.id!!, item.quantity)))
        )
    }

    private fun refundAllOf(sellerId: Long) {
        val refund = requestRefundOf(sellerId, RefundReason.CHANGE_OF_MIND)
        if (refund.status == RefundStatus.REQUESTED) refundCommandService.approveRefund(refund.id, sellerId)
    }

    private fun codeOf(action: () -> Unit): String? =
        runCatching(action).exceptionOrNull()?.let { (it as? BusinessException)?.errorCode?.code ?: it.toString() }

    private fun notifications(type: String): List<Map<String, Any>> {
        val data = argumentCaptor<Map<String, Any>>()
        verify(transactionalEventPublisher, atLeast(1)).publishEvent(any(), any(), any(), data.capture(), any(), any())
        return data.allValues.filter { it["type"] == type }
    }

    private fun shippings(): List<String> = jdbcTemplate.queryForList(
        "SELECT CONCAT(COALESCE(seller_id, '주문 전체'), ':', status) FROM shippings WHERE order_id = ? ORDER BY id", String::class.java, orderId
    )

    private fun orderStatus(): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    private fun orderDeliveredAt(): LocalDateTime? =
        jdbcTemplate.queryForObject("SELECT delivered_at FROM orders WHERE id = ?", LocalDateTime::class.java, orderId)

    private fun shippingDeliveredAt(sellerId: Long): LocalDateTime? = jdbcTemplate.queryForObject(
        "SELECT delivered_at FROM shippings WHERE order_id = ? AND seller_id = ?", LocalDateTime::class.java, orderId, sellerId
    )

    private fun savePaidOrder(): Long {
        val address = ShippingAddressRequest("받는 사람", "010-1234-5678", "06236", "서울시 강남구", "101호").toShippingAddress()
        val saved = orderRepository.saveAndFlush(Order.create(BUYER_ID, BigDecimal("40000"), address)).id!!
        listOf(SELLER_A, SELLER_B).forEach { sellerId ->
            orderItemRepository.saveAndFlush(
                OrderItem.create(
                    orderId = saved, sellerId = sellerId, productId = sellerId, productName = "상품-$sellerId",
                    productPrice = BigDecimal("10000"), quantity = 2
                )
            )
        }
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", saved)
        val payment = PaymentInfo(
            id = PAYMENT_ID, orderId = saved, amount = BigDecimal("40000"), pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
        )
        whenever(paymentQueryPort.findByOrderId(saved)).thenReturn(payment)
        whenever(paymentQueryPort.findById(PAYMENT_ID)).thenReturn(payment)
        whenever(paymentQueryPort.findStatusAfterRunningChange(saved)).thenReturn("SUCCESS")
        return saved
    }

    companion object {
        private const val BUYER_ID = 41L
        private const val SELLER_A = 51L
        private const val SELLER_B = 62L
        private const val PAYMENT_ID = 905L
        private val ARRIVED_AT: LocalDateTime = LocalDateTime.of(2027, 1, 2, 10, 30)
    }
}
