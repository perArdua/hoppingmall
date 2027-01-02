package com.hoppingmall.order.order.service

import org.springframework.data.repository.findByIdOrNull
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.enum.OrderCancelReason
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.order.exception.OrderPartiallyRefundedException
import com.hoppingmall.order.order.exception.OrderPartiallyShippedException
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.common.BusinessException
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.order.domain.Order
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
    private val stockRestorationRecorder: StockRestorationRecorder,
    private val stockRestorationDelivery: StockRestorationDelivery,
    private val paymentCommandPort: PaymentCommandPort,
    private val transactionalEventPublisher: TransactionalEventPublisher,
    private val orderMetrics: OrderMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val refundRepository: RefundRepository
) {

    private val log = LoggerFactory.getLogger(OrderCommandServiceImpl::class.java)

    private val cancellationBlockingRefundStatuses = setOf(RefundStatus.APPROVED, RefundStatus.COMPLETED)

    fun cancelOrder(buyerId: Long, orderId: Long): OrderResponse {
        val order = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException() 

        if (order.buyerId != buyerId) {
            throw OrderAccessDeniedException()
        }

        if (!order.isCancellable()) {
            throw refusalOf(order)
        }

        val orderItems = orderItemRepository.findByOrderId(orderId)

        when (order.status) {
            OrderStatus.PAYING -> {
                if (!cancelPayingOrder(orderId, OrderCancelReason.BUYER_BEFORE_PAYMENT)) {
                    throw OrderInvalidStatusException()
                }
            }
            OrderStatus.CREATED -> {
                transactionTemplate.execute {
                    orderRepository.lockById(orderId)
                    val target = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
                    if (target.status != OrderStatus.CREATED) {
                        throw OrderInvalidStatusException()
                    }
                    target.cancel(OrderCancelReason.BUYER_BEFORE_PAYMENT)
                    stockRestorationRecorder.record(orderId)
                }
                stockRestorationDelivery.deliverNow(orderId)
            }
            OrderStatus.PAID, OrderStatus.CANCEL_FAILED -> {
                val expectedStatus = order.status
                transactionTemplate.execute {
                    orderRepository.lockById(orderId)
                    val target = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
                    if (target.status != expectedStatus) {
                        throw refusalOf(target)
                    }
                    if (refundRepository.existsByOrderIdAndStatusInAndDeletedAtIsNull(orderId, cancellationBlockingRefundStatuses)) {
                        throw OrderPartiallyRefundedException()
                    }
                    refundRepository.findByOrderIdAndStatusAndDeletedAtIsNull(orderId, RefundStatus.REQUESTED)
                        .forEach { it.reject(ORDER_CANCELLED_REASON, buyerId) }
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

    private fun refusalOf(order: Order): BusinessException =
        if (order.status == OrderStatus.SHIPPED && orderRepository.isShippedPerSeller(order.id!!)) OrderPartiallyShippedException()
        else OrderInvalidStatusException()

    fun cancelPayingOrder(orderId: Long, reason: OrderCancelReason): Boolean {
        val won = transactionTemplate.execute {
            orderRepository.lockById(orderId)
            val target = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
            if (target.status != OrderStatus.PAYING) {
                return@execute false
            }
            target.cancel(reason)
            stockRestorationRecorder.record(orderId)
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
        stockRestorationDelivery.deliverNow(orderId)
        return true
    }

    companion object {
        private const val ORDER_CANCELLED_REASON = "주문 취소"
    }
}
