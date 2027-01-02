package com.hoppingmall.order.shipping.domain

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.enum.ShippingStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("주문의 상품, 끝난 환불, 배송으로 주문 상태를 정한다")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderParcelsTest {

    private val itemOfA = item(1L, SELLER_A, "상품A")
    private val itemOfB = item(2L, SELLER_B, "상품B")
    private val twoSellers = listOf(itemOfA, itemOfB)

    @Test
    fun 배송이_없으면_주문을_그대로_둔다() {
        assertThat(parcels(twoSellers).orderStatus()).isNull()
        assertThat(parcels(listOf(itemOfA)).orderStatus()).isNull()
    }

    @Test
    fun 떠난_배송이_없으면_결제_완료다() {
        listOf(ShippingStatus.PREPARING, ShippingStatus.CANCELLED, ShippingStatus.FAILED).forEach {
            assertThat(parcels(twoSellers, shipping(SELLER_A, it)).orderStatus()).isEqualTo(OrderStatus.PAID)
        }
    }

    @Test
    fun 하나라도_떠났으면_배송_중이다() {
        listOf(ShippingStatus.IN_TRANSIT, ShippingStatus.DELIVERED).forEach { departed ->
            assertThat(parcels(twoSellers, shipping(SELLER_A, departed)).orderStatus()).isEqualTo(OrderStatus.SHIPPED)
            listOf(ShippingStatus.PREPARING, ShippingStatus.IN_TRANSIT, ShippingStatus.CANCELLED, ShippingStatus.FAILED).forEach { other ->
                assertThat(parcels(twoSellers, shipping(SELLER_A, departed), shipping(SELLER_B, other)).orderStatus())
                    .isEqualTo(OrderStatus.SHIPPED)
            }
        }
    }

    @Test
    fun 모두_도착하면_배송_완료이고_도착_시각은_먼저_등록했든_나중이든_마지막_도착이다() {
        val early = shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT)
        val late = shipping(SELLER_B, ShippingStatus.DELIVERED, ARRIVED_AT.plusDays(2))

        listOf(parcels(twoSellers, early, late), parcels(twoSellers, late, early)).forEach {
            assertThat(it.orderStatus()).isEqualTo(OrderStatus.DELIVERED)
            assertThat(it.lastArrivedAt()).isEqualTo(ARRIVED_AT.plusDays(2))
        }
    }

    @Test
    fun 상품이_모두_환불된_판매자는_기다리지_않고_그_판매자의_도착_시각도_쓰지_않는다() {
        val arrived = shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT)
        val refundedB = mapOf(2L to 2L)

        assertThat(parcels(twoSellers, arrived, refunds = refundedB).orderStatus()).isEqualTo(OrderStatus.DELIVERED)
        val withLaterArrival = parcels(
            twoSellers, arrived, shipping(SELLER_B, ShippingStatus.DELIVERED, ARRIVED_AT.plusDays(3)), refunds = refundedB
        )
        assertThat(withLaterArrival.lastArrivedAt()).isEqualTo(ARRIVED_AT)
    }

    @Test
    fun 상품이_하나라도_남은_판매자는_기다린다() {
        val arrived = shipping(SELLER_A, ShippingStatus.DELIVERED)
        val anotherOfB = item(3L, SELLER_B, "상품C")

        assertThat(parcels(twoSellers, arrived, refunds = mapOf(2L to 1L)).orderStatus()).isEqualTo(OrderStatus.SHIPPED)
        assertThat(parcels(twoSellers + anotherOfB, arrived, refunds = mapOf(2L to 2L)).orderStatus()).isEqualTo(OrderStatus.SHIPPED)
    }

    @Test
    fun 모두_환불되면_주문을_그대로_둔다() {
        val arrived = shipping(SELLER_A, ShippingStatus.DELIVERED)

        assertThat(parcels(twoSellers, arrived, refunds = mapOf(1L to 2L, 2L to 2L)).orderStatus()).isNull()
    }

    @Test
    fun 판매자가_하나이거나_비어_있는_배송은_환불과_상관없이_그_배송_하나로_정한다() {
        val allRefunded = mapOf(1L to 2L, 2L to 2L)
        listOf(
            ShippingStatus.PREPARING to OrderStatus.PAID, ShippingStatus.IN_TRANSIT to OrderStatus.SHIPPED,
            ShippingStatus.DELIVERED to OrderStatus.DELIVERED, ShippingStatus.FAILED to OrderStatus.PAID
        ).forEach { (shippingStatus, orderStatus) ->
            listOf(emptyMap(), allRefunded).forEach { refunds ->
                assertThat(parcels(listOf(itemOfA), shipping(SELLER_A, shippingStatus), refunds = refunds).orderStatus()).isEqualTo(orderStatus)
                assertThat(parcels(twoSellers, shipping(null, shippingStatus), refunds = refunds).orderStatus()).isEqualTo(orderStatus)
            }
        }
    }

    @Test
    fun 구매자에게는_가장_덜_간_배송을_보이고_등록하지_않은_판매자가_있으면_보일_배송이_없다() {
        val arrived = shipping(SELLER_A, ShippingStatus.DELIVERED)
        val onTheWay = shipping(SELLER_B, ShippingStatus.IN_TRANSIT)
        val failed = shipping(SELLER_B, ShippingStatus.FAILED)

        assertThat(parcels(twoSellers, arrived, onTheWay).leastAdvanced()).isSameAs(onTheWay)
        assertThat(parcels(twoSellers, arrived, failed).leastAdvanced()).isSameAs(failed)
        assertThat(parcels(twoSellers, arrived).leastAdvanced()).isNull()
        assertThat(parcels(twoSellers, arrived, refunds = mapOf(2L to 2L)).leastAdvanced()).isSameAs(arrived)
        assertThat(parcels(listOf(itemOfA), arrived).leastAdvanced()).isSameAs(arrived)
        val wholeOrder = shipping(null, ShippingStatus.DELIVERED)
        assertThat(parcels(twoSellers, wholeOrder).leastAdvanced()).isSameAs(wholeOrder)
    }

    @Test
    fun 상품_이름은_남은_상품으로_적고_긴_이름은_자른다() {
        val longName = item(3L, SELLER_A, "가".repeat(80))

        assertThat(parcels(listOf(itemOfA, longName, itemOfB)).goodsOf(SELLER_A)).isEqualTo("상품A 외 1건")
        assertThat(parcels(listOf(itemOfA, longName, itemOfB), refunds = mapOf(1L to 2L)).goodsOf(SELLER_A)).isEqualTo("가".repeat(50))
        assertThat(parcels(twoSellers, refunds = mapOf(1L to 2L)).goodsOf(SELLER_A)).isEqualTo("상품A")
    }

    @Test
    fun 취소되거나_환불로_닫혔거나_이미_배송_완료된_주문은_배송을_따라_바뀌지_않는다() {
        val deliveredAt = LocalDateTime.of(2026, 12, 1, 9, 0)
        val onTheWay = parcels(twoSellers, shipping(SELLER_A, ShippingStatus.IN_TRANSIT))
        listOf(OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED, OrderStatus.CANCELLED, OrderStatus.REFUNDED, OrderStatus.DELIVERED)
            .forEach { status ->
                val order = order(status, deliveredAt)

                order.followShippings(onTheWay)
                order.followShippings(parcels(listOf(itemOfA), shipping(SELLER_A, ShippingStatus.DELIVERED, ARRIVED_AT)))

                assertThat(order.status).isEqualTo(status)
                assertThat(order.deliveredAt).isEqualTo(deliveredAt)
            }
    }

    private fun order(status: OrderStatus, deliveredAt: LocalDateTime?) =
        Order.create(buyerId = 1L, totalAmount = BigDecimal("40000")).also {
            ReflectionTestUtils.setField(it, "status", status)
            ReflectionTestUtils.setField(it, "deliveredAt", deliveredAt)
        }

    private fun parcels(items: List<OrderItem>, vararg shippings: Shipping, refunds: Map<Long, Long> = emptyMap()) =
        OrderParcels(items, refunds, shippings.toList())

    private fun item(id: Long, sellerId: Long, name: String) = OrderItem.create(
        orderId = 10L, sellerId = sellerId, productId = id, productName = name, productPrice = BigDecimal("10000"), quantity = 2
    ).also { ReflectionTestUtils.setField(it, "id", id) }

    private fun shipping(sellerId: Long?, status: ShippingStatus, deliveredAt: LocalDateTime? = null) = Shipping.create(
        orderId = 10L, buyerId = 1L, carrierName = "택배", trackingNumber = "T-1",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시", sellerId = sellerId
    ).also {
        it.status = status
        deliveredAt?.let { at -> it.recordDelivery(at) }
    }

    companion object {
        private const val SELLER_A = 5L
        private const val SELLER_B = 6L
        private val ARRIVED_AT = LocalDateTime.of(2027, 1, 2, 10, 30)
    }
}
