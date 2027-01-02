package com.hoppingmall.order.shipping.service

import org.springframework.data.repository.findByIdOrNull
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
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
    private val orderRepository: OrderRepository
) : ShippingQueryService {

    override fun getShippingByOrderId(orderId: Long, userId: Long, isAdmin: Boolean): ShippingResponse {
        val shipping = OrderShippings(shippingRepository.findAllByOrderIdOrderById(orderId)).shownTo(userId)
            ?: throw ShippingNotFoundException()
        return respond(shipping, userId, isAdmin)
    }

    override fun getShipping(shippingId: Long, userId: Long, isAdmin: Boolean): ShippingResponse {
        val shipping = shippingRepository.findByIdOrNull(shippingId) ?: throw ShippingNotFoundException()
        return respond(shipping, userId, isAdmin)
    }

    private fun respond(shipping: Shipping, userId: Long, isAdmin: Boolean): ShippingResponse {
        if (isAdmin || shipping.buyerId == userId) return ShippingResponse.from(shipping)
        if (!orderItemRepository.existsByOrderIdAndSellerId(shipping.orderId, userId)) {
            throw ShippingAccessDeniedException()
        }
        return ShippingResponse.forSeller(shipping, orderRepository.findByIdOrNull(shipping.orderId)?.status)
    }
}
