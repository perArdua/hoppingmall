package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.config.OrderConsumerGroups
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.order.order.enum.OrderCancelReason
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
class OrderSagaConsumer(
    private val sagaEventLogRepository: SagaEventLogRepository,
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val inventoryCommandPort: InventoryCommandPort,
    private val stockRestorationRecorder: StockRestorationRecorder,
    private val stockRestorationDelivery: StockRestorationDelivery,
    private val transactionalEventPublisher: TransactionalEventPublisher,
    private val objectMapper: ObjectMapper,
    private val kafkaEventMapper: KafkaEventMapper,
    private val transactionTemplate: TransactionTemplate,
    private val sagaCompensationMetrics: SagaCompensationMetrics,
    private val paymentReturnRecorder: PaymentReturnRecorder
) {
    private val logger = LoggerFactory.getLogger(OrderSagaConsumer::class.java)

    private enum class RemoteDecision { CONFIRM, TIMEOUT_OWNED, ORDER_CANCELLED }

    @KafkaListener(topics = [KafkaTopics.PAYMENT], groupId = OrderConsumerGroups.ORDER_SAGA)
    fun handlePaymentCompleted(message: String) {
        val event = kafkaEventMapper.readValue(message, PaymentCompletedEvent::class.java)
        val eventId = "$PAYMENT_COMPLETED_EVENT_PREFIX${event.transactionId}"

        val existingLog = sagaEventLogRepository.findByEventId(eventId)
        if (existingLog != null && existingLog.isFullyCompleted()) {
            logger.info("이미 처리된 결제 완료 이벤트: $eventId")
            return
        }

        val reservationIds = if (existingLog == null || !existingLog.isStepCompleted(SagaEventLog.LOCAL_COMPLETED)) {
            executeLocalPhase(event, eventId)
        } else {
            reconstructReservationIds(event.orderId)
        }

        if (reservationIds == null) return

        executeRemotePhase(eventId, event, reservationIds)
    }

    private fun executeLocalPhase(event: PaymentCompletedEvent, eventId: String): List<String>? {
        return transactionTemplate.execute {
            orderRepository.lockById(event.orderId)
            val order = orderRepository.findByIdOrNull(event.orderId)
            if (order == null) {
                logger.error("주문을 찾을 수 없음: orderId=${event.orderId}")
                return@execute null
            }

            if (order.status !in setOf(OrderStatus.CREATED, OrderStatus.PAYING)) {
                logger.warn("주문 상태가 CREATED/PAYING이 아님: orderId=${event.orderId}, status=${order.status}")
                if (order.status == OrderStatus.CANCELLED) {
                    requestLatePaymentCancellation(event)
                }
                val log = sagaEventLogRepository.findByEventId(eventId)
                    ?: SagaEventLog(
                        eventId = eventId,
                        eventType = "PAYMENT_COMPLETED",
                        orderId = event.orderId,
                        paymentId = event.paymentId,
                        paymentAmount = event.amount
                    )
                log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
                log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
                sagaEventLogRepository.save(log)
                return@execute null
            }

            if (order.status == OrderStatus.CREATED) {
                order.updateStatus(OrderStatus.PAYING)
            }
            order.updateStatus(OrderStatus.PAID)
            orderRepository.save(order)

            val log = SagaEventLog(
                eventId = eventId,
                eventType = "PAYMENT_COMPLETED",
                orderId = event.orderId,
                paymentId = event.paymentId,
                paymentAmount = event.amount
            )
            log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            sagaEventLogRepository.save(log)

            orderItemRepository.findByOrderId(event.orderId).mapNotNull { it.reservationId }.distinct()
        }
    }

    private fun requestLatePaymentCancellation(event: PaymentCompletedEvent) {
        paymentReturnRecorder.record(event.orderId)
        transactionalEventPublisher.publishEvent(
            aggregateType = "Order",
            aggregateId = event.orderId.toString(),
            eventType = "PaymentCancellationRequested",
            eventData = mapOf(
                "eventType" to "PaymentCancellationRequested",
                "eventId" to "cancel-late-${event.transactionId}",
                "orderId" to event.orderId
            ),
            topic = KafkaTopics.PAYMENT_COMPENSATION,
            partitionKey = event.orderId.toString()
        )
        logger.warn("취소된 주문에 늦게 온 결제 완료, 결제 취소 요청: orderId=${event.orderId}, paymentId=${event.paymentId}")
    }

    private fun executeRemotePhase(eventId: String, event: PaymentCompletedEvent, reservationIds: List<String>) {
        val decision = transactionTemplate.execute { decideUnderOrderLock(eventId, event.orderId, markConfirmed = false) }
            ?: RemoteDecision.CONFIRM
        if (decision != RemoteDecision.CONFIRM) {
            skipConfirmation(eventId, event, reservationIds, decision)
            return
        }

        val confirmed = reservationIds.isEmpty() || confirmOrLeaveToResend(eventId, event.orderId, reservationIds) ?: return
        if (!confirmed) {
            compensateFailedConfirmation(eventId, event)
            return
        }

        val completion = transactionTemplate.execute { decideUnderOrderLock(eventId, event.orderId, markConfirmed = true) }
            ?: RemoteDecision.CONFIRM
        if (completion != RemoteDecision.CONFIRM) {
            logger.warn("재고 확정 중 주문 처리가 넘어가 확정 결과를 따르지 않음: orderId=${event.orderId}, decision=$completion")
            skipConfirmation(eventId, event, reservationIds, completion)
            return
        }
        logger.info("주문 결제 확정: orderId=${event.orderId}")
    }

    private fun confirmOrLeaveToResend(eventId: String, orderId: Long, reservationIds: List<String>): Boolean? =
        try {
            inventoryCommandPort.confirmReservations(reservationIds)
        } catch (e: Exception) {
            if (sagaEventLogRepository.findByEventId(eventId)?.isStockConfirmationOpen() != true) throw e
            logger.warn("재고 확정의 답을 받지 못함, 다시 보내기에 맡김: orderId=$orderId, cause=$e")
            null
        }

    private fun decideUnderOrderLock(eventId: String, orderId: Long, markConfirmed: Boolean): RemoteDecision {
        orderRepository.lockById(orderId)
        val log = sagaEventLogRepository.findByEventId(eventId)
        if (log != null && log.isTimeoutClaimed()) return RemoteDecision.TIMEOUT_OWNED

        if (orderRepository.findByIdOrNull(orderId)?.status == OrderStatus.CANCELLED) return RemoteDecision.ORDER_CANCELLED

        if (markConfirmed) {
            log!!.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(log)
        }
        return RemoteDecision.CONFIRM
    }

    private fun skipConfirmation(eventId: String, event: PaymentCompletedEvent, reservationIds: List<String>, decision: RemoteDecision) {
        if (decision == RemoteDecision.TIMEOUT_OWNED) {
            logger.warn("타임아웃 보상이 맡은 주문의 결제 완료, 재고 확정 생략: orderId=${event.orderId}")
            return
        }
        if (reservationIds.isNotEmpty()) {
            inventoryCommandPort.cancelReservations(reservationIds)
            inventoryCommandPort.cancelConfirmedReservations(reservationIds)
        }

        transactionTemplate.execute {
            val log = sagaEventLogRepository.findByEventId(eventId)!!
            log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(log)
            requestLatePaymentCancellation(event)
        }
        logger.warn("취소된 주문의 결제 완료, 재고 확정 생략: orderId=${event.orderId}")
    }

    fun compensateFailedConfirmation(eventId: String, event: PaymentCompletedEvent) {
        sagaCompensationMetrics.recordTriggered()
        val startTime = System.currentTimeMillis()
        var restorationRecorded = false
        val compensated = transactionTemplate.execute {
            orderRepository.lockById(event.orderId)
            val log = sagaEventLogRepository.findByEventId(eventId)
            if (log != null && log.isTimeoutClaimed()) {
                logger.warn("타임아웃 보상이 맡은 주문, 확정 실패 보상 생략: orderId=${event.orderId}")
                return@execute false
            }

            val order = orderRepository.findByIdOrNull(event.orderId) ?: return@execute false
            if (order.status != OrderStatus.PAID || !order.isCancellable()) {
                log?.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
                log?.let { sagaEventLogRepository.save(it) }
                logger.warn("결제 완료 상태가 아닌 주문, 확정 실패 역보상 생략: orderId=${event.orderId}, status=${order.status}")
                return@execute false
            }
            if (log != null && !log.isStockConfirmationOpen() && orderRepository.hasCompletedRefund(event.orderId)) {
                log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
                sagaEventLogRepository.save(log)
                sagaCompensationMetrics.recordSkippedForRefund()
                logger.warn("재고 확정을 더 기다리지 않는 주문에 끝난 환불이 있어 확정 실패 역보상 생략: orderId=${event.orderId}")
                return@execute false
            }
            order.updateStatus(OrderStatus.CANCEL_REQUESTED)
            order.cancel(OrderCancelReason.STOCK_REFUSED)
            orderRepository.save(order)
            orderRepository.cancelPreparingShipping(event.orderId)
            restorationRecorded = stockRestorationRecorder.recordForSagaCancel(event.orderId)
            paymentReturnRecorder.record(event.orderId)

            transactionalEventPublisher.publishEvent(
                aggregateType = "Order",
                aggregateId = event.orderId.toString(),
                eventType = "PaymentReversalRequested",
                eventData = mapOf(
                    "eventType" to "PaymentReversalRequested",
                    "eventId" to "reversal-${event.transactionId}",
                    "orderId" to event.orderId,
                    "paymentId" to event.paymentId,
                    "amount" to event.amount.toPlainString(),
                    "userId" to event.userId,
                    "reason" to "INVENTORY_CONFIRM_FAILED"
                ),
                topic = KafkaTopics.PAYMENT_REVERSAL,
                partitionKey = event.orderId.toString()
            )
            transactionalEventPublisher.publishOrderCancelledNotification(event.orderId, order)

            log?.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            log?.let { sagaEventLogRepository.save(it) }
            true
        } ?: false

        if (compensated) {
            if (restorationRecorded) stockRestorationDelivery.deliverNow(event.orderId)
            sagaCompensationMetrics.recordSuccess()
            sagaCompensationMetrics.recordRecoveryTime(System.currentTimeMillis() - startTime)
            logger.warn("재고 확정 실패로 주문 취소 + 결제 역보상 요청: orderId=${event.orderId}")
        }
    }

    private fun reconstructReservationIds(orderId: Long): List<String>? {
        val orderItems = orderItemRepository.findByOrderId(orderId)
        if (orderItems.isEmpty()) return null
        return orderItems.mapNotNull { it.reservationId }.distinct()
    }

    @KafkaListener(topics = [KafkaTopics.PAYMENT_COMPENSATION], groupId = OrderConsumerGroups.ORDER_SAGA)
    fun handlePaymentCompensation(message: String) {
        val node = objectMapper.readTree(message)
        val eventType = node.get("eventType")?.asText()
        if (eventType != null && eventType.startsWith("PaymentCancellation")) {
            return
        }
        val eventId = node.get("eventId")?.asText() ?: return

        val existingLog = sagaEventLogRepository.findByEventId(eventId)
        if (existingLog != null && existingLog.isFullyCompleted()) {
            logger.info("이미 처리된 보상 이벤트: $eventId")
            return
        }

        val orderId = node.get("orderId")?.asLong() ?: return

        sagaCompensationMetrics.recordTriggered()
        val startTime = System.currentTimeMillis()

        val cancelled = if (existingLog == null || !existingLog.isStepCompleted(SagaEventLog.LOCAL_COMPLETED)) {
            cancelOrderForCompensation(eventId, orderId, eventType)
        } else {
            recordRestorationOfCancelledOrder(orderId, existingLog)
        }

        if (!cancelled) return

        stockRestorationDelivery.deliverNow(orderId)

        sagaCompensationMetrics.recordSuccess()
        sagaCompensationMetrics.recordRecoveryTime(System.currentTimeMillis() - startTime)
        logger.info("결제 보상 처리 완료 (재고 복원 기록 + 주문 CANCELLED): orderId=$orderId")
    }

    private fun recordRestorationOfCancelledOrder(orderId: Long, existingLog: SagaEventLog): Boolean {
        transactionTemplate.execute {
            orderRepository.lockById(orderId)
            stockRestorationRecorder.record(orderId)
            existingLog.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(existingLog)
        }
        return true
    }

    private fun cancelOrderForCompensation(eventId: String, orderId: Long, eventType: String?): Boolean {
        return transactionTemplate.execute {
            orderRepository.lockById(orderId)
            val order = orderRepository.findByIdOrNull(orderId)
            if (order == null) {
                logger.error("주문을 찾을 수 없음: orderId=$orderId")
                return@execute false
            }

            val log = SagaEventLog(eventId = eventId, eventType = "PAYMENT_COMPENSATION", orderId = orderId)
            log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)

            if (order.status == OrderStatus.CANCEL_REQUESTED) {
                sagaEventLogRepository.save(log)
                logger.info("취소 요청 중인 주문의 결제 보상은 취소 결과 처리에 맡김: orderId=$orderId")
                return@execute false
            }

            if (eventType == PAYMENT_CANCELLED && order.status in CANCELLED_PAYMENT_ALIGNABLE_STATUSES) {
                val reason =
                    if (order.status == OrderStatus.CANCEL_FAILED) OrderCancelReason.BUYER_AFTER_PAYMENT else OrderCancelReason.PAYMENT_CANCELLED
                order.updateStatus(OrderStatus.CANCEL_REQUESTED)
                order.cancel(reason)
                orderRepository.save(order)
                orderRepository.cancelPreparingShipping(orderId)
                stockRestorationRecorder.record(orderId)
                sagaEventLogRepository.save(log)
                logger.warn("결제가 취소된 결제 완료 주문, 주문 취소 + 재고 복원 기록: orderId=$orderId")
                return@execute true
            }

            if (!order.isCancellable()) {
                sagaEventLogRepository.save(log)
                logger.warn("취소할 수 없는 주문의 결제 보상, 예약 취소 생략: orderId=$orderId, status=${order.status}")
                return@execute false
            }

            order.cancel(
                when (eventType) {
                    PAYMENT_CANCELLED -> OrderCancelReason.PAYMENT_CANCELLED
                    PAYMENT_FAILED -> OrderCancelReason.PAYMENT_FAILED
                    else -> OrderCancelReason.UNKNOWN
                }
            )
            orderRepository.save(order)
            stockRestorationRecorder.record(orderId)
            sagaEventLogRepository.save(log)
            true
        } ?: false
    }

    companion object {
        const val PAYMENT_COMPLETED_EVENT_PREFIX = "payment-completed-"
        private const val PAYMENT_CANCELLED = "PaymentCancelled"
        private const val PAYMENT_FAILED = "PaymentFailed"
        private val CANCELLED_PAYMENT_ALIGNABLE_STATUSES = setOf(OrderStatus.PAID, OrderStatus.CANCEL_FAILED)
    }
}
