package com.hoppingmall.order.order.service

import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.common.NotificationType
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.outbox.service.TransactionalEventPublisher

internal fun TransactionalEventPublisher.publishOrderCancelledNotification(orderId: Long, order: Order) {
    publishEvent(
        aggregateType = "Order",
        aggregateId = orderId.toString(),
        eventType = "OrderCancelledNotificationRequested",
        eventData = mapOf(
            "eventType" to "OrderCancelledNotificationRequested",
            "eventId" to "order-cancelled-$orderId",
            "userId" to order.buyerId,
            "type" to NotificationType.ORDER_CANCELLED.name,
            "title" to "주문이 취소되었습니다",
            "content" to "주문번호 $orderId: ${order.cancelReason!!.message}",
            "metadata" to orderNotificationMetadata(orderId)
        ),
        topic = KafkaTopics.NOTIFICATION,
        partitionKey = order.buyerId.toString()
    )
}
