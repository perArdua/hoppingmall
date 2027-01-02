package com.hoppingmall.order.order.dto.response

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.enum.ShippingStatus
import java.math.BigDecimal
import java.time.LocalDateTime

data class SellerOrderResponse(
    val id: Long,
    val status: OrderStatus,
    val sellerTotalAmount: BigDecimal,
    val items: List<OrderItemResponse>,
    val createdAt: LocalDateTime,
    val shippingAddress: OrderShippingAddressResponse? = null,
    val awaitingStockConfirmation: Boolean = false,
    val shippingId: Long? = null,
    val shippingStatus: ShippingStatus? = null
) {
    companion object {
        fun summary(
            order: Order,
            sellerItems: List<OrderItem>,
            awaitingStockConfirmation: Boolean,
            shipping: Shipping?
        ): SellerOrderResponse = of(order, sellerItems, null, awaitingStockConfirmation, shipping)

        fun detail(
            order: Order,
            sellerItems: List<OrderItem>,
            shipping: Shipping?,
            awaitingStockConfirmation: Boolean = false
        ): SellerOrderResponse =
            of(
                order,
                sellerItems,
                order.shippingAddress
                    ?.takeIf { order.status.isRecipientVisibleToSeller(shipping?.status) }
                    ?.let { OrderShippingAddressResponse.from(it) },
                awaitingStockConfirmation,
                shipping
            )

        private fun of(
            order: Order,
            sellerItems: List<OrderItem>,
            shippingAddress: OrderShippingAddressResponse?,
            awaitingStockConfirmation: Boolean,
            shipping: Shipping?
        ) =
            SellerOrderResponse(
                id = order.id!!,
                status = order.status,
                sellerTotalAmount = sellerItems.fold(BigDecimal.ZERO) { acc, item -> acc.add(item.totalPrice) },
                items = sellerItems.sortedBy { it.id }.map { OrderItemResponse.from(it) },
                createdAt = order.createdAt,
                shippingAddress = shippingAddress,
                awaitingStockConfirmation = awaitingStockConfirmation,
                shippingId = shipping?.id,
                shippingStatus = shipping?.status
            )
    }
}
