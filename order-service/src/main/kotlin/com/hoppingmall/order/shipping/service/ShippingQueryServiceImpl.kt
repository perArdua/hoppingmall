package com.hoppingmall.order.shipping.service

import org.springframework.data.repository.findByIdOrNull
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.domain.OrderParcels
import com.hoppingmall.order.shipping.domain.OrderShippings
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.response.ShippingResponse
import com.hoppingmall.order.shipping.exception.ShippingAccessDeniedException
import com.hoppingmall.order.shipping.exception.ShippingNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true)
class ShippingQueryServiceImpl(
    private val shippingRepository: ShippingRepository,
    private val orderItemRepository: OrderItemRepository,
    private val orderRepository: OrderRepository,
    private val refundRepository: RefundRepository
) : ShippingQueryService {

    override fun getShippingByOrderId(orderId: Long, userId: Long, isAdmin: Boolean): ShippingResponse {
        val shippings = shippingRepository.findAllByOrderIdOrderById(orderId)
        val first = shippings.firstOrNull() ?: throw ShippingNotFoundException()
        if (isAdmin || first.buyerId == userId) {
            return ShippingResponse.from(leastAdvancedOf(orderId, shippings) ?: throw ShippingNotFoundException())
        }
        if (!orderItemRepository.existsByOrderIdAndSellerId(orderId, userId)) {
            throw ShippingAccessDeniedException()
        }
        return responseForSeller(OrderShippings(shippings).coveringSeller(userId) ?: throw ShippingNotFoundException())
    }

    override fun getShipping(shippingId: Long, userId: Long, isAdmin: Boolean): ShippingResponse {
        val shipping = shippingRepository.findByIdOrNull(shippingId) ?: throw ShippingNotFoundException()
        if (isAdmin || shipping.buyerId == userId) return ShippingResponse.from(shipping)
        val isOthers = shipping.sellerId != null && shipping.sellerId != userId
        if (isOthers || !orderItemRepository.existsByOrderIdAndSellerId(shipping.orderId, userId)) {
            throw ShippingAccessDeniedException()
        }
        return responseForSeller(shipping)
    }

    private fun leastAdvancedOf(orderId: Long, shippings: List<Shipping>): Shipping? = OrderParcels(
        orderItemRepository.findByOrderId(orderId),
        refundRepository.findCompletedQuantities(orderId).associate { it.orderItemId to it.quantity },
        shippings
    ).leastAdvanced()

    private fun responseForSeller(shipping: Shipping): ShippingResponse =
        ShippingResponse.forSeller(shipping, orderRepository.findByIdOrNull(shipping.orderId)?.status)
}
