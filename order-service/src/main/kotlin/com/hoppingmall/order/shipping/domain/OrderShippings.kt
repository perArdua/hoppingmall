package com.hoppingmall.order.shipping.domain

import com.hoppingmall.order.shipping.enum.ShippingStatus

class OrderShippings(private val shippings: List<Shipping>) {

    val wholeOrder: Shipping? = shippings.firstOrNull { it.sellerId == null }

    fun coveringSeller(sellerId: Long?): Shipping? =
        shippings.firstOrNull { it.sellerId == sellerId } ?: wholeOrder

    fun hasOtherSellerThan(sellerId: Long?): Boolean = shippings.any { it.sellerId != null && it.sellerId != sellerId }

    fun isEveryDelivered(): Boolean = shippings.isNotEmpty() && shippings.all { it.status == ShippingStatus.DELIVERED }
}
