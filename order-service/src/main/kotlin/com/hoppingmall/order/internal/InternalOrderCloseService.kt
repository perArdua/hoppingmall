package com.hoppingmall.order.internal

import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundNotCompletedException
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class InternalOrderCloseService(
    private val orderRepository: OrderRepository,
    private val refundRepository: RefundRepository,
    private val shippingRepository: ShippingRepository
) {

    @Transactional
    fun close(orderId: Long): OrderClosing {
        orderRepository.lockById(orderId)
        val order = orderRepository.findByIdOrNull(orderId) ?: return OrderClosing.NO_ORDER
        if (order.isCancelled() || order.isRefunded()) {
            return OrderClosing.ALREADY_CLOSED
        }
        if (!refundRepository.existsByOrderIdAndStatusAndIsFullRefundTrueAndDeletedAtIsNull(orderId, RefundStatus.COMPLETED)) {
            throw RefundNotCompletedException()
        }
        shippingRepository.findIdDeliveredAsWhole(orderId)?.let { shippingRepository.coverWholeOrder(it) }
        order.completeRefund()
        orderRepository.save(order)
        orderRepository.cancelPreparingShipping(orderId)
        return OrderClosing.CLOSED
    }

    enum class OrderClosing { CLOSED, ALREADY_CLOSED, NO_ORDER }
}
