package com.hoppingmall.order.shipping.domain

import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.enum.ShippingStatus
import java.time.LocalDateTime

class OrderParcels(
    private val items: List<OrderItem>,
    private val completedRefundQuantities: Map<Long, Long>,
    private val shippings: List<Shipping>
) {

    private val orderShippings = OrderShippings(shippings)

    private val sellerIds = items.map { it.sellerId }.distinct()

    val isShippedAsOne: Boolean = sellerIds.size < 2 || orderShippings.wholeOrder != null

    private val awaited: List<Shipping?> =
        if (isShippedAsOne) shippings
        else sellerIds.filterNot(::isRefunded).map { orderShippings.coveringSeller(it) }

    fun isRefunded(sellerId: Long): Boolean {
        val sellerItems = items.filter { it.sellerId == sellerId }
        return sellerItems.isNotEmpty() && sellerItems.none(::isRemaining)
    }

    fun orderStatus(): OrderStatus? = when {
        shippings.isEmpty() || awaited.isEmpty() -> null
        awaited.all { it?.status == ShippingStatus.DELIVERED } -> OrderStatus.DELIVERED
        shippings.any { it.status in DEPARTED } -> OrderStatus.SHIPPED
        else -> OrderStatus.PAID
    }

    fun lastArrivedAt(): LocalDateTime? = awaited.mapNotNull { it?.deliveredAt ?: it?.updatedAt }.maxOrNull()

    fun countNotArrivedExcept(shipping: Shipping): Int =
        awaited.count { it !== shipping && it?.status != ShippingStatus.DELIVERED }

    fun leastAdvanced(): Shipping? {
        val shown = awaited.ifEmpty { shippings }
        if (null in shown) return null
        return shown.filterNotNull().minByOrNull { PROGRESS.indexOf(it.status) }
    }

    fun goodsOf(sellerId: Long): String {
        val sellerItems = items.filter { it.sellerId == sellerId }
        val goods = sellerItems.filter(::isRemaining).ifEmpty { sellerItems }
        val first = goods.first().productName.take(MAX_NAME_LENGTH)
        return if (goods.size == 1) first else "$first 외 ${goods.size - 1}건"
    }

    private fun isRemaining(item: OrderItem): Boolean =
        (item.id?.let { completedRefundQuantities[it] } ?: 0L) < item.quantity

    companion object {
        private const val MAX_NAME_LENGTH = 50
        private val DEPARTED = setOf(ShippingStatus.IN_TRANSIT, ShippingStatus.DELIVERED)
        private val PROGRESS = listOf(
            ShippingStatus.CANCELLED, ShippingStatus.FAILED, ShippingStatus.PREPARING, ShippingStatus.IN_TRANSIT, ShippingStatus.DELIVERED
        )
    }
}
