package com.hoppingmall.order.shipping.dto.response

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.enum.ShippingStatus
import java.time.LocalDateTime

data class ShippingResponse(
    val id: Long,
    val orderId: Long,
    val buyerId: Long?,
    val status: ShippingStatus,
    val attempt: Int,
    val carrierName: String,
    val trackingNumber: String,
    val recipientName: String?,
    val recipientPhone: String?,
    val recipientAddress: String?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?
) {
    companion object {
        fun from(shipping: Shipping): ShippingResponse {
            return ShippingResponse(
                id = shipping.id!!,
                orderId = shipping.orderId,
                buyerId = shipping.buyerId,
                status = shipping.status,
                attempt = shipping.attempt,
                carrierName = shipping.carrierName,
                trackingNumber = shipping.trackingNumber,
                recipientName = shipping.recipientName,
                recipientPhone = shipping.recipientPhone,
                recipientAddress = shipping.recipientAddress,
                createdAt = shipping.createdAt,
                updatedAt = shipping.updatedAt
            )
        }

        fun forSeller(shipping: Shipping, orderStatus: OrderStatus?): ShippingResponse {
            val full = from(shipping)
            if (orderStatus?.isRecipientVisibleToSeller(shipping.status) == true) return full.copy(buyerId = null)
            return full.copy(buyerId = null, recipientName = null, recipientPhone = null, recipientAddress = null)
        }
    }
}
