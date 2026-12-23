package com.hoppingmall.order.order.service

import com.hoppingmall.order.cartItem.domain.CartItem
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.dto.response.OrderPriceChange
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.dto.response.toCreatedResponse
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderCartChangedException
import com.hoppingmall.order.order.exception.OrderEmptyItemsException
import com.hoppingmall.order.order.exception.OrderPriceChangedException
import com.hoppingmall.order.order.exception.OrderProductNotFoundException
import com.hoppingmall.order.order.exception.OrderProductUnavailableException
import com.hoppingmall.order.order.exception.OrderReservationFencedException
import com.hoppingmall.order.order.exception.OrderSelfPurchaseException
import com.hoppingmall.order.order.exception.OrderTotalAmountExceededException
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.OrderStockReservation
import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.port.ProductQueryUnavailableException
import com.hoppingmall.idempotency.IdempotencyTxRecorder
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal

@Service
class OrderCommandServiceImpl(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val cartItemRepository: CartItemRepository,
    private val productQueryPort: ProductQueryPort,
    private val inventoryCommandPort: InventoryCommandPort,
    private val orderMetrics: OrderMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val reservationFence: ReservationFence,
    private val idempotencyTxRecorder: IdempotencyTxRecorder,
    private val orderStockReservation: OrderStockReservation,
    private val orderCancellation: OrderCancellation
) : OrderCommandService {

    private val log = LoggerFactory.getLogger(javaClass)

    @Value("\${order.timeout.paying-minutes:15}")
    private var payingTimeoutMinutes: Long = 15

    override fun createOrder(buyerId: Long, request: OrderCreateRequest): OrderResponse {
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

        val items = cartItems.groupBy { it.productId }.map { (productId, rows) -> productId to rows.sumOf { it.quantity } }
        val reservationMap = orderStockReservation.reserveStock(items)

        val response = try {
            createOrderInTransaction(buyerId, request, cartItems, productMap, reservationMap, totalAmount)
        } catch (e: Exception) {
            val cancellable = abortedReservations(reservationMap.values.distinct())
            if (cancellable.isNotEmpty()) {
                runCatching { inventoryCommandPort.cancelReservations(cancellable) }
                    .onFailure { log.warn("주문 저장 실패 후 예약 취소 실패: rids={}, cause={}", cancellable, e.javaClass.simpleName, it) }
            }
            throw e
        }
        orderMetrics.recordOrderCreated(totalAmount)
        return response
    }

    private fun abortedReservations(reservationIds: List<String>): List<String> =
        runCatching { reservationFence.abortForCancel(reservationIds) }
            .onFailure { log.warn("예약 취소 결정 기록 실패, 취소하지 않고 만료에 맡김: rids={}", reservationIds, it) }
            .getOrDefault(emptyList())

    private fun createOrderInTransaction(
        buyerId: Long,
        request: OrderCreateRequest,
        cartItems: List<CartItem>,
        productMap: Map<Long, ProductInfo>,
        reservationMap: Map<Long, String>,
        totalAmount: BigDecimal
    ): OrderResponse =
        transactionTemplate.execute {
            if (reservationFence.link(reservationMap.values).isNotEmpty()) {
                throw OrderReservationFencedException()
            }
            val order = orderRepository.save(
                Order.create(
                    buyerId = buyerId,
                    totalAmount = totalAmount,
                    shippingAddress = request.shippingAddress?.toShippingAddress()
                )
            )

            val orderItems = cartItems.map { cartItem ->
                val product = productMap.getValue(cartItem.productId)
                OrderItem.create(
                    orderId = order.id!!,
                    sellerId = product.sellerId,
                    productId = cartItem.productId,
                    productName = product.name,
                    productPrice = product.price,
                    quantity = cartItem.quantity,
                    reservationId = reservationMap[cartItem.productId],
                    withdrawalRestricted = product.withdrawalRestricted,
                    withdrawalRestrictionReason = product.withdrawalRestrictionReason
                )
            }
            val savedOrderItems = orderItemRepository.saveAll(orderItems)
            order.updateStatus(OrderStatus.PAYING)

            claimCartItems(buyerId, cartItems)

            log.info("주문 생성: orderId={}, buyerId={}, totalAmount={}, itemCount={}", order.id, buyerId, totalAmount, orderItems.size)
            val response = OrderResponse.from(order, savedOrderItems, payingTimeoutMinutes)
            idempotencyTxRecorder.recordIfPending { response.toCreatedResponse() }
            response
        }!!

    private fun claimCartItems(buyerId: Long, cartItems: List<CartItem>) {
        val claimed = cartItems.sortedBy { it.id }.all { cartItemRepository.deleteUnchanged(it.id!!, buyerId, it.quantity) == 1 }
        if (!claimed) {
            throw OrderCartChangedException()
        }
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

    override fun cancelOrder(buyerId: Long, orderId: Long): OrderResponse =
        orderCancellation.cancelOrder(buyerId, orderId)

    override fun cancelPayingOrder(orderId: Long): Boolean =
        orderCancellation.cancelPayingOrder(orderId)
}
