package com.hoppingmall.order.internal

import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundException
import com.hoppingmall.order.refund.exception.code.RefundErrorCode
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/api/v1")
class InternalOrderController(
    private val orderRepository: OrderRepository,
    private val refundRepository: RefundRepository
) {

    @PostMapping("/orders/{orderId}/cancel")
    @Transactional
    fun cancelOrder(@PathVariable orderId: Long): ResponseEntity<Void> {
        val order = orderRepository.findByIdOrNull(orderId)
            ?: return ResponseEntity.notFound().build()
        if (order.isCancelled() || order.isRefunded()) {
            return ResponseEntity.ok().build()
        }
        if (order.isRefundable()) {
            if (!refundRepository.existsByOrderIdAndStatusAndIsFullRefundTrueAndDeletedAtIsNull(orderId, RefundStatus.COMPLETED)) {
                throw RefundException(RefundErrorCode.REFUND_NOT_COMPLETED)
            }
            order.completeRefund()
        } else {
            order.updateStatus(com.hoppingmall.order.order.enum.OrderStatus.CANCELLED)
        }
        orderRepository.save(order)
        orderRepository.cancelPreparingShipping(orderId)
        return ResponseEntity.ok().build()
    }
}
