package com.hoppingmall.order.order.dto.response

import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.shipping.domain.OrderShippings
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.enum.ShippingStatus
import java.time.LocalDateTime

data class OrderShippingResponse(
    val sellerId: Long?,
    val orderItemIds: List<Long>,
    val registered: Boolean,
    val status: ShippingStatus?,
    val carrierName: String?,
    val trackingNumber: String?,
    val deliveredAt: LocalDateTime?
) {
    companion object {
        fun listOf(orderItems: List<OrderItem>, shippings: List<Shipping>): List<OrderShippingResponse> {
            val orderShippings = OrderShippings(shippings)
            orderShippings.wholeOrder?.let { return listOf(of(null, orderItems, it)) }
            return orderItems.groupBy { it.sellerId }
                .map { (sellerId, sellerItems) -> of(sellerId, sellerItems, orderShippings.coveringSeller(sellerId)) }
        }

        private fun of(sellerId: Long?, items: List<OrderItem>, shipping: Shipping?) = OrderShippingResponse(
            sellerId = sellerId,
            orderItemIds = items.map { it.id!! },
            registered = shipping != null,
            status = shipping?.status,
            carrierName = shipping?.carrierName,
            trackingNumber = shipping?.trackingNumber,
            deliveredAt = shipping?.deliveredAt
        )
    }
}
