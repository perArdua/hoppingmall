package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.common.NotificationType
import com.hoppingmall.order.config.OrderConsumerGroups
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
class OrderCancellationResultConsumer(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val sagaEventLogRepository: SagaEventLogRepository,
    private val inventoryCommandPort: InventoryCommandPort,
    private val transactionalEventPublisher: TransactionalEventPublisher,
    private val objectMapper: ObjectMapper,
    private val transactionTemplate: TransactionTemplate,
    private val paymentQueryPort: PaymentQueryPort
) {
    private val logger = LoggerFactory.getLogger(OrderCancellationResultConsumer::class.java)

    @KafkaListener(topics = [KafkaTopics.PAYMENT_COMPENSATION], groupId = OrderConsumerGroups.ORDER_CANCELLATION_RESULT)
    fun handleCancellationResult(message: String) {
        val node = objectMapper.readTree(message)
        val eventType = node.get("eventType")?.asText() ?: return

        when (eventType) {
            "PaymentCancellationCompleted" -> handleCompleted(node)
            "PaymentCancellationFailed" -> handleFailed(node)
            else -> return
        }
    }

    private fun handleCompleted(node: com.fasterxml.jackson.databind.JsonNode) {
        val eventId = node.get("eventId")?.asText() ?: return
        val orderId = node.get("orderId")?.asLong() ?: return

        val existingLog = sagaEventLogRepository.findByEventId(eventId)
        if (existingLog != null && existingLog.isFullyCompleted()) {
            logger.info("이미 처리된 취소 완료 이벤트: $eventId")
            return
        }

        completeCancellation(eventId, orderId, existingLog)
    }

    private fun completeCancellation(eventId: String, orderId: Long, existingLog: SagaEventLog?) {
        val log = if (existingLog == null || !existingLog.isStepCompleted(SagaEventLog.LOCAL_COMPLETED)) {
            executeCompletedLocalPhase(eventId, orderId, existingLog) ?: return
        } else {
            existingLog
        }

        restoreInventory(orderId)

        transactionTemplate.execute {
            log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(log)
        }

        logger.info("결제 취소 완료 처리: orderId=$orderId, CANCELLED 전환 + 재고 복구")
    }

    private fun executeCompletedLocalPhase(eventId: String, orderId: Long, existingLog: SagaEventLog?): SagaEventLog? {
        return transactionTemplate.execute {
            orderRepository.lockById(orderId)
            val order = orderRepository.findByIdOrNull(orderId)
            if (order == null) {
                logger.error("주문을 찾을 수 없음: orderId=$orderId")
                return@execute null
            }

            if (order.status !in CANCELLATION_COMPLETABLE_STATUSES) {
                logger.warn("CANCEL_REQUESTED·CANCEL_FAILED가 아닌 주문: orderId=$orderId, status=${order.status}")
                return@execute null
            }

            if (order.status == OrderStatus.CANCEL_FAILED) {
                logger.warn("결제 취소 완료 이벤트로 CANCEL_FAILED 주문을 취소 완료로 맞춤: orderId=$orderId, eventId=$eventId")
                order.updateStatus(OrderStatus.CANCEL_REQUESTED)
            }
            order.updateStatus(OrderStatus.CANCELLED)
            orderRepository.save(order)

            val log = existingLog ?: SagaEventLog(
                eventId = eventId,
                eventType = "PAYMENT_CANCELLATION_COMPLETED",
                orderId = orderId
            )
            log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            val savedLog = sagaEventLogRepository.save(log)

            transactionalEventPublisher.publishEvent(
                aggregateType = "Order",
                aggregateId = orderId.toString(),
                eventType = "OrderCancellationNotificationRequested",
                eventData = mapOf(
                    "eventType" to "OrderCancellationNotificationRequested",
                    "eventId" to "notif-cancel-$eventId",
                    "userId" to order.buyerId,
                    "type" to "PAYMENT_CANCELLED",
                    "title" to "주문이 취소되었습니다",
                    "content" to "주문번호 ${orderId}의 결제 취소가 완료되었습니다.",
                    "metadata" to orderNotificationMetadata(orderId)
                ),
                topic = KafkaTopics.NOTIFICATION,
                partitionKey = orderId.toString()
            )

            savedLog
        }
    }

    private fun restoreInventory(orderId: Long) {
        val orderItems = orderItemRepository.findByOrderId(orderId)
        val reservationIds = orderItems.mapNotNull { it.reservationId }
        if (reservationIds.isNotEmpty()) {
            inventoryCommandPort.cancelConfirmedReservations(reservationIds)
        } else {
            orderItems.forEach { item ->
                inventoryCommandPort.increaseStock(item.productId, item.quantity)
            }
        }
    }

    private fun handleFailed(node: com.fasterxml.jackson.databind.JsonNode) {
        val eventId = node.get("eventId")?.asText() ?: return
        val orderId = node.get("orderId")?.asLong() ?: return
        val reason = node.get("reason")?.asText() ?: "알 수 없는 오류"

        val existingLog = sagaEventLogRepository.findByEventId(eventId)
        if (existingLog != null && existingLog.isFullyCompleted()) {
            logger.info("이미 처리된 취소 실패 이벤트: $eventId")
            return
        }

        if (existingLog?.isStepCompleted(SagaEventLog.LOCAL_COMPLETED) == true || isPaymentAlreadyCancelled(orderId)) {
            logger.warn("결제가 이미 취소돼 취소 실패 이벤트를 취소 완료로 마무리: orderId=$orderId, eventId=$eventId, 사유=$reason")
            completeCancellation(eventId, orderId, existingLog)
            return
        }

        val transitioned = transactionTemplate.execute {
            val order = orderRepository.findByIdOrNull(orderId)
            if (order == null) {
                logger.error("주문을 찾을 수 없음: orderId=$orderId")
                return@execute false
            }

            if (order.status != OrderStatus.CANCEL_REQUESTED) {
                logger.warn("CANCEL_REQUESTED가 아닌 주문: orderId=$orderId, status=${order.status}")
                return@execute false
            }

            order.updateStatus(OrderStatus.CANCEL_FAILED)
            orderRepository.save(order)

            val log = existingLog ?: SagaEventLog(
                eventId = eventId,
                eventType = "PAYMENT_CANCELLATION_FAILED",
                orderId = orderId
            )
            log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(log)

            transactionalEventPublisher.publishEvent(
                aggregateType = "Order",
                aggregateId = orderId.toString(),
                eventType = "OrderCancellationFailedNotificationRequested",
                eventData = mapOf(
                    "eventType" to "OrderCancellationFailedNotificationRequested",
                    "eventId" to "notif-cancel-fail-$eventId",
                    "userId" to (order.buyerId),
                    "type" to NotificationType.ORDER_CANCEL_FAILED.name,
                    "title" to "취소 처리에 실패했습니다",
                    "content" to "주문번호 ${orderId}의 결제 취소가 실패했습니다. 고객센터로 문의해주세요. 사유: $reason",
                    "metadata" to orderNotificationMetadata(orderId)
                ),
                topic = KafkaTopics.NOTIFICATION,
                partitionKey = orderId.toString()
            )
            true
        }

        if (transitioned == true) {
            logger.warn("결제 취소 실패 처리: orderId=$orderId, CANCEL_FAILED 전환, 사유=$reason")
        }
    }

    private fun isPaymentAlreadyCancelled(orderId: Long): Boolean {
        if (orderRepository.findByIdOrNull(orderId)?.status != OrderStatus.CANCEL_REQUESTED) {
            return false
        }
        return paymentQueryPort.findByOrderIdOrThrowIfUnavailable(orderId)?.status == PAYMENT_CANCELLED
    }

    companion object {
        private const val PAYMENT_CANCELLED = "CANCELLED"
        private val CANCELLATION_COMPLETABLE_STATUSES = setOf(OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED)
    }
}
