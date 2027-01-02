package com.hoppingmall.order.shipping.domain

import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.shipping.exception.ShippingInvalidStatusException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

@DisplayName("주문의 배송 가운데 어느 것을 쓸지 고른다")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderShippingsTest {

    @Test
    fun 배송이_하나면_누가_묻든_그_배송이다() {
        listOf(shipping(SELLER_ID), shipping(null)).forEach { only ->
            val shippings = OrderShippings(listOf(only))

            listOf(SELLER_ID, OTHER_SELLER_ID, null).forEach { assertThat(shippings.coveringSeller(it)).isSameAs(only) }
            assertThat(shippings.shownTo(BUYER_ID)).isSameAs(only)
        }
    }

    @Test
    fun 배송이_없으면_고를_것도_없고_배송_완료도_아니다() {
        val shippings = OrderShippings(emptyList())

        assertThat(shippings.coveringSeller(SELLER_ID)).isNull()
        assertThat(shippings.shownTo(BUYER_ID)).isNull()
        assertThat(shippings.isEveryDelivered()).isFalse()
    }

    @Test
    fun 배송이_여럿이면_판매자는_자기_배송만_받는다() {
        val first = shipping(SELLER_ID)
        val second = shipping(OTHER_SELLER_ID)
        val shippings = OrderShippings(listOf(first, second))

        assertThat(shippings.coveringSeller(SELLER_ID)).isSameAs(first)
        assertThat(shippings.coveringSeller(OTHER_SELLER_ID)).isSameAs(second)
        assertThat(shippings.coveringSeller(THIRD_SELLER_ID)).isNull()
        assertThat(shippings.coveringSeller(null)).isNull()
    }

    @Test
    fun 자기_배송이_없는_판매자는_주문_전체를_덮는_배송을_받는다() {
        val own = shipping(SELLER_ID)
        val wholeOrder = shipping(null)
        val shippings = OrderShippings(listOf(own, wholeOrder))

        assertThat(shippings.coveringSeller(SELLER_ID)).isSameAs(own)
        assertThat(shippings.coveringSeller(OTHER_SELLER_ID)).isSameAs(wholeOrder)
    }

    @Test
    fun 배송이_여럿인_주문을_조회하면_판매자는_자기_배송을_구매자는_먼저_등록된_배송을_본다() {
        val first = shipping(SELLER_ID)
        val second = shipping(OTHER_SELLER_ID)
        val shippings = OrderShippings(listOf(first, second))

        assertThat(shippings.shownTo(OTHER_SELLER_ID)).isSameAs(second)
        assertThat(shippings.shownTo(BUYER_ID)).isSameAs(first)
    }

    @Test
    fun 배송이_모두_도착해야_배송_완료다() {
        val arrived = shipping(SELLER_ID).delivered()

        assertThat(OrderShippings(listOf(arrived)).isEveryDelivered()).isTrue()
        assertThat(OrderShippings(listOf(arrived, shipping(OTHER_SELLER_ID))).isEveryDelivered()).isFalse()
        assertThat(OrderShippings(listOf(arrived, shipping(OTHER_SELLER_ID).delivered())).isEveryDelivered()).isTrue()
    }

    @Test
    fun 도착_시각은_도착한_배송에_한_번만_적힌다() {
        val onTheWay = shipping(SELLER_ID).apply { updateStatus(ShippingStatus.IN_TRANSIT) }
        assertThatThrownBy { onTheWay.recordDelivery(ARRIVED_AT) }.isInstanceOf(ShippingInvalidStatusException::class.java)
        assertThat(onTheWay.deliveredAt).isNull()

        onTheWay.updateStatus(ShippingStatus.DELIVERED)
        onTheWay.recordDelivery(ARRIVED_AT)

        assertThatThrownBy { onTheWay.recordDelivery(ARRIVED_AT.plusDays(1)) }.isInstanceOf(ShippingInvalidStatusException::class.java)
        assertThat(onTheWay.deliveredAt).isEqualTo(ARRIVED_AT)
    }

    private fun Shipping.delivered() = apply {
        updateStatus(ShippingStatus.IN_TRANSIT)
        updateStatus(ShippingStatus.DELIVERED)
    }

    private fun shipping(sellerId: Long?) = Shipping.create(
        orderId = 10L, buyerId = BUYER_ID, carrierName = "CJ대한통운", trackingNumber = "TRK-1",
        recipientName = "홍길동", recipientPhone = "010-1234-5678", recipientAddress = "서울시 강남구", sellerId = sellerId
    )

    companion object {
        private const val BUYER_ID = 1L
        private const val SELLER_ID = 5L
        private const val OTHER_SELLER_ID = 6L
        private const val THIRD_SELLER_ID = 7L
        private val ARRIVED_AT = LocalDateTime.of(2027, 1, 3, 10, 0)
    }
}
