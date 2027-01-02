package com.hoppingmall.order.order.service

import org.springframework.data.repository.findByIdOrNull
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.dto.response.SellerOrderResponse
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderNotFoundException
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.domain.SliceImpl
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true)
class OrderQueryServiceImpl(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val stockConfirmationWindow: StockConfirmationWindow
) : OrderQueryService {

    @Value("\${order.timeout.paying-minutes:15}")
    private var payingTimeoutMinutes: Long = 15

    override fun getOrder(orderId: Long, userId: Long, isAdmin: Boolean): OrderResponse {
        val order = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
        if (order.buyerId != userId && !isAdmin) {
            throw OrderAccessDeniedException()
        }

        val orderItems = orderItemRepository.findByOrderId(orderId)
        return OrderResponse.from(order, orderItems, payingTimeoutMinutes)
    }

    override fun getMyOrders(buyerId: Long, pageable: Pageable): Slice<OrderResponse> {
        val orderSlice = orderRepository.findByBuyerId(buyerId, pageable)
        val orderIds = orderSlice.content.mapNotNull { it.id }
        val orderItemMap = orderItemRepository.findByOrderIdIn(orderIds)
            .groupBy { it.orderId }

        return orderSlice.map { order ->
            OrderResponse.from(order, orderItemMap[order.id] ?: emptyList(), payingTimeoutMinutes)
        }
    }

    override fun getSellerOrders(sellerId: Long, status: OrderStatus?, pageable: Pageable): Slice<SellerOrderResponse> {
        val page = Pageable.ofSize(pageable.pageSize).withPage(pageable.pageNumber)
        val orderSlice = when {
            status == null -> orderRepository.findSellerOrders(sellerId, SELLER_HIDDEN_STATUSES, page)
            status in SELLER_HIDDEN_STATUSES -> return SliceImpl(emptyList(), page, false)
            else -> orderRepository.findSellerOrdersByStatus(sellerId, status, page)
        }
        val orderIds = orderSlice.content.mapNotNull { it.id }
        val sellerItems = if (orderIds.isEmpty()) emptyMap()
        else orderItemRepository.findByOrderIdInAndSellerId(orderIds, sellerId).groupBy { it.orderId }
        val awaiting = stockConfirmationWindow.orderIdsAwaitingConfirmation(
            orderSlice.content.filter { it.status == OrderStatus.PAID }.flatMap { sellerItems[it.id] ?: emptyList() }
        )
        return orderSlice.map { order ->
            SellerOrderResponse.summary(order, sellerItems[order.id] ?: emptyList(), order.id in awaiting)
        }
    }

    override fun getSellerOrder(orderId: Long, sellerId: Long): SellerOrderResponse {
        val order = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
        if (order.status in SELLER_HIDDEN_STATUSES) {
            throw OrderNotFoundException()
        }
        val sellerItems = orderItemRepository.findByOrderIdInAndSellerId(listOf(orderId), sellerId)
        if (sellerItems.isEmpty()) {
            throw OrderAccessDeniedException()
        }
        val awaiting = order.status == OrderStatus.PAID &&
            orderId in stockConfirmationWindow.orderIdsAwaitingConfirmation(sellerItems)
        return SellerOrderResponse.detail(order, sellerItems, awaiting)
    }

    companion object {
        private val SELLER_HIDDEN_STATUSES = setOf(OrderStatus.CREATED, OrderStatus.PAYING)
    }
}
