package com.hoppingmall.order.shipping.domain

import com.hoppingmall.order.shipping.enum.ShippingStatus

class OrderShippings(private val shippings: List<Shipping>) {

    fun coveringSeller(sellerId: Long?): Shipping? =
        shippings.firstOrNull { it.sellerId == sellerId }
            ?: shippings.firstOrNull { it.sellerId == null }
            ?: shippings.singleOrNull()

    fun shownTo(viewerId: Long): Shipping? = coveringSeller(viewerId) ?: shippings.firstOrNull()

    fun hasArrivedFrom(sellerId: Long): Boolean =
        shippings.any { (it.sellerId == sellerId || it.sellerId == null) && it.status == ShippingStatus.DELIVERED }

    fun isEveryDelivered(): Boolean = shippings.isNotEmpty() && shippings.all { it.status == ShippingStatus.DELIVERED }
}
