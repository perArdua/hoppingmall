package com.hoppingmall.order.order.service

import com.hoppingmall.order.cartItem.domain.CartItem
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.dto.response.OrderPriceChange
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderEmptyItemsException
import com.hoppingmall.order.order.exception.OrderPriceChangedException
import com.hoppingmall.order.order.exception.OrderProductNotFoundException
import com.hoppingmall.order.order.exception.OrderProductUnavailableException
import com.hoppingmall.order.order.exception.OrderSelfPurchaseException
import com.hoppingmall.order.order.exception.OrderTotalAmountExceededException
import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.port.ProductQueryUnavailableException
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
class OrderCreationCheck(
    private val cartItemRepository: CartItemRepository,
    private val productQueryPort: ProductQueryPort
) {

    fun check(buyerId: Long, request: OrderCreateRequest): CheckedCart {
        val cartItems = cartItemRepository.findAllById(request.cartItemIds)

        if (cartItems.isEmpty() || cartItems.size != request.cartItemIds.distinct().size) {
            throw OrderEmptyItemsException()
        }

        val hasOtherBuyerItem = cartItems.any { it.buyerId != buyerId }
        if (hasOtherBuyerItem) {
            throw OrderAccessDeniedException()
        }

        val productIds = cartItems.map { it.productId }.distinct()
        val productMap = findProducts(productIds).associateBy { it.id }
        productIds.forEach { productId ->
            if (!productMap.containsKey(productId)) throw OrderProductNotFoundException()
        }
        if (productMap.values.any { it.sellerId == buyerId }) {
            throw OrderSelfPurchaseException()
        }

        val priceChanges = priceChanges(cartItems, productMap, request)
        if (priceChanges.isNotEmpty()) {
            throw OrderPriceChangedException(priceChanges)
        }

        val totalAmount = cartItems.fold(BigDecimal.ZERO) { acc, it -> acc.add(productMap.getValue(it.productId).price.multiply(BigDecimal(it.quantity))) }
        if (totalAmount > Order.MAX_TOTAL_AMOUNT) {
            throw OrderTotalAmountExceededException()
        }

        return CheckedCart(cartItems, productMap, totalAmount)
    }

    private fun priceChanges(
        cartItems: List<CartItem>,
        productMap: Map<Long, ProductInfo>,
        request: OrderCreateRequest
    ): List<OrderPriceChange> {
        val expectedPrices = request.expectedPrices.associate { it.cartItemId to it.productPrice }
        return cartItems.mapNotNull { cartItem ->
            val expectedPrice = expectedPrices[cartItem.id] ?: return@mapNotNull null
            val currentPrice = productMap.getValue(cartItem.productId).price
            if (expectedPrice.compareTo(currentPrice) == 0) return@mapNotNull null
            OrderPriceChange(
                cartItemId = cartItem.id!!,
                productId = cartItem.productId,
                expectedPrice = expectedPrice,
                currentPrice = currentPrice
            )
        }
    }

    private fun findProducts(productIds: List<Long>): List<ProductInfo> =
        try {
            productQueryPort.findProductsByIds(productIds)
        } catch (e: ProductQueryUnavailableException) {
            throw OrderProductUnavailableException()
        }

    data class CheckedCart(
        val cartItems: List<CartItem>,
        val productMap: Map<Long, ProductInfo>,
        val totalAmount: BigDecimal
    )
}
