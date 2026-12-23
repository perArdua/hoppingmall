package com.hoppingmall.order.order.service

import org.springframework.data.repository.findByIdOrNull
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.order.exception.OrderPartiallyRefundedException
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentCommandPort
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
class OrderCancellation(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val inventoryCommandPort: InventoryCommandPort,
    private val paymentCommandPort: PaymentCommandPort,
    private val transactionalEventPublisher: TransactionalEventPublisher,
    private val orderMetrics: OrderMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val refundRepository: RefundRepository
) {

    private val log = LoggerFactory.getLogger(OrderCommandServiceImpl::class.java)

    private val cancellationBlockingRefundStatuses = setOf(RefundStatus.REQUESTED, RefundStatus.APPROVED, RefundStatus.COMPLETED)

    fun cancelOrder(buyerId: Long, orderId: Long): OrderResponse {
        val order = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException() 

        if (order.buyerId != buyerId) {
            throw OrderAccessDeniedException()
        }

        if (!order.isCancellable()) {
            throw OrderInvalidStatusException()
        }

        val orderItems = orderItemRepository.findByOrderId(orderId)

        when (order.status) {
            OrderStatus.PAYING -> {
                if (!cancelPaying(orderId, orderItems)) {
                    throw OrderInvalidStatusException()
                }
            }
            OrderStatus.CREATED -> {
                transactionTemplate.execute {
                    val target = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException() 
                    target.updateStatus(OrderStatus.CANCELLED)
                }
                restoreInventory(orderItems)
            }
            OrderStatus.PAID, OrderStatus.CANCEL_FAILED -> {
                val expectedStatus = order.status
                transactionTemplate.execute {
                    orderRepository.lockById(orderId)
                    val target = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
                    if (target.status != expectedStatus) {
                        throw OrderInvalidStatusException()
                    }
                    if (refundRepository.existsByOrderIdAndStatusInAndDeletedAtIsNull(orderId, cancellationBlockingRefundStatuses)) {
                        throw OrderPartiallyRefundedException()
                    }
                    target.requestCancellation()
                    orderRepository.cancelPreparingShipping(orderId)
                    transactionalEventPublisher.publishEvent(
                        aggregateType = "Order",
                        aggregateId = orderId.toString(),
                        eventType = "PaymentCancellationRequested",
                        eventData = mapOf(
                            "eventType" to "PaymentCancellationRequested",
                            "eventId" to "cancel-$orderId-${System.currentTimeMillis()}",
                            "orderId" to orderId
                        ),
                        topic = KafkaTopics.PAYMENT_COMPENSATION,
                        partitionKey = orderId.toString()
                    )
                }
            }
            else -> throw OrderInvalidStatusException()
        }

        val updatedOrder = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException() 
        orderMetrics.recordOrderCancelled()
        log.info("주문 취소: orderId={}, buyerId={}, status={}", orderId, buyerId, updatedOrder.status)
        return OrderResponse.from(updatedOrder, orderItems)
    }

    fun cancelPayingOrder(orderId: Long): Boolean =
        cancelPaying(orderId, orderItemRepository.findByOrderId(orderId))

    private fun cancelPaying(orderId: Long, orderItems: List<OrderItem>): Boolean {
        val won = transactionTemplate.execute {
            orderRepository.lockById(orderId)
            val target = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
            if (target.status != OrderStatus.PAYING) {
                return@execute false
            }
            target.updateStatus(OrderStatus.CANCELLED)
            true
        } ?: false
        if (!won) {
            log.info("PAYING이 아니게 된 주문의 결제 전 취소 생략: orderId={}", orderId)
            return false
        }

        val result = paymentCommandPort.cancelPayment(orderId)
        if (result == PaymentCancellationResult.FAILED) {
            log.warn("결제 전 주문 취소 중 결제 취소 호출 실패, 늦게 온 결제 완료는 취소 요청으로 되돌림: orderId={}", orderId)
        } else {
            log.info("결제 전 주문 취소: orderId={}, payment={}", orderId, result)
        }
        restoreInventory(orderItems)
        return true
    }

    private fun restoreInventory(orderItems: List<OrderItem>) {
        val reservationIds = orderItems.mapNotNull { it.reservationId }
        if (reservationIds.isNotEmpty()) {
            inventoryCommandPort.cancelReservations(reservationIds)
        } else {
            orderItems.forEach { orderItem ->
                inventoryCommandPort.increaseStock(orderItem.productId, orderItem.quantity)
            }
        }
    }
}
