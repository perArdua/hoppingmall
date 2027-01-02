package com.hoppingmall.order.shipping.service

import org.springframework.data.repository.findByIdOrNull
import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.order.common.NotificationType
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.dto.response.OrderResponse
import com.hoppingmall.order.order.dto.response.SellerOrderResponse
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.order.exception.OrderShippingAddressRequiredException
import com.hoppingmall.order.order.service.StockConfirmationWindow
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.order.shipping.domain.OrderShippings
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingCreateRequest
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.dto.response.ShippingResponse
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.shipping.exception.ShippingAccessDeniedException
import com.hoppingmall.order.shipping.exception.ShippingAlreadyExistsException
import com.hoppingmall.order.shipping.exception.ShippingNotFoundException
import com.hoppingmall.order.shipping.exception.ShippingOrderRefundedException
import com.hoppingmall.order.shipping.exception.ShippingPaymentNotValidException
import com.hoppingmall.order.shipping.exception.ShippingPaymentUnavailableException
import com.hoppingmall.order.shipping.exception.ShippingRecipientNotAllowedException
import com.hoppingmall.order.shipping.exception.ShippingSelfOrderException
import com.hoppingmall.order.shipping.exception.ShippingStockNotConfirmedException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime

@Service
class ShippingCommandServiceImpl(
    private val shippingRepository: ShippingRepository,
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val refundRepository: RefundRepository,
    private val transactionalEventPublisher: TransactionalEventPublisher,
    private val objectMapper: ObjectMapper,
    private val paymentQueryPort: PaymentQueryPort,
    private val stockConfirmationWindow: StockConfirmationWindow,
    transactionManager: PlatformTransactionManager
) : ShippingCommandService {

    private val transactionTemplate = TransactionTemplate(transactionManager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(isolation = Isolation.READ_COMMITTED)
    override fun createShipping(sellerId: Long, request: ShippingCreateRequest, isAdmin: Boolean): ShippingResponse {
        orderRepository.lockById(request.orderId)
        val order = orderRepository.findByIdOrNull(request.orderId) ?: throw OrderNotFoundException()

        val orderItems = orderItemRepository.findByOrderId(request.orderId)
        if (orderItems.isEmpty()) {
            throw OrderNotFoundException()
        }
        if (!isAdmin && orderItems.none { it.sellerId == sellerId }) {
            throw ShippingAccessDeniedException()
        }
        if (!isAdmin && order.buyerId == sellerId) {
            throw ShippingSelfOrderException()
        }

        if (order.status != OrderStatus.PAID) {
            throw OrderInvalidStatusException()
        }
        requireNotFullyRefunded(request.orderId)

        val recipient = recipientOf(order, request)

        shippingOf(request.orderId, sellerId, isAdmin)?.let { existing ->
            if (!existing.canRestart()) {
                throw ShippingAlreadyExistsException()
            }
            existing.restart(request.carrierName, request.trackingNumber, recipient.name, recipient.phone, recipient.address)
            return responseFor(existing, order, isAdmin)
        }

        val shipping = Shipping.create(
            orderId = request.orderId,
            buyerId = order.buyerId,
            carrierName = request.carrierName,
            trackingNumber = request.trackingNumber,
            recipientName = recipient.name,
            recipientPhone = recipient.phone,
            recipientAddress = recipient.address,
            sellerId = orderItems.map { it.sellerId }.distinct().singleOrNull()
        )

        val savedShipping = try {
            shippingRepository.save(shipping).also { shippingRepository.flush() }
        } catch (e: DataIntegrityViolationException) {
            throw ShippingAlreadyExistsException()
        }
        return responseFor(savedShipping, order, isAdmin)
    }

    override fun updateShippingStatus(
        sellerId: Long,
        shippingId: Long,
        request: ShippingStatusUpdateRequest,
        isAdmin: Boolean
    ): ShippingResponse {
        val orderId = shippingRepository.findOrderIdById(shippingId) ?: throw ShippingNotFoundException()
        val payment = askPaymentToStart(orderId, sellerId, request.status, isAdmin)

        return transactionTemplate.execute {
            orderRepository.lockById(orderId)
            shippingRepository.lockOrderIdById(shippingId)
            val shipping = shippingRepository.findByIdOrNull(shippingId) ?: throw ShippingNotFoundException()

            val order = orderRepository.findByIdOrNull(shipping.orderId) ?: throw OrderNotFoundException()

            if (!isAdmin && !orderItemRepository.existsByOrderIdAndSellerId(shipping.orderId, sellerId)) {
                throw ShippingAccessDeniedException()
            }
            if (!isAdmin && order.buyerId == sellerId) {
                throw ShippingSelfOrderException()
            }

            moveShipping(shipping, order, request.status, payment)

            responseFor(shipping, order, isAdmin)
        }!!
    }

    override fun updateStatusByOrder(userId: Long, orderId: Long, status: OrderStatus, isAdmin: Boolean): OrderResponse {
        val target = shippingStatusOf(status)
        val payment = askPaymentToStart(orderId, userId, target, isAdmin)
        return transactionTemplate.execute {
            val order = moveByOrder(userId, orderId, target, isAdmin, payment)
            OrderResponse.from(order, orderItemRepository.findByOrderId(orderId))
        }!!
    }

    override fun updateStatusByOrderAsSeller(sellerId: Long, orderId: Long, status: OrderStatus): SellerOrderResponse {
        val target = shippingStatusOf(status)
        val payment = askPaymentToStart(orderId, sellerId, target, false)
        return transactionTemplate.execute {
            val order = moveByOrder(sellerId, orderId, target, false, payment)
            SellerOrderResponse.detail(order, orderItemRepository.findByOrderIdInAndSellerId(listOf(orderId), sellerId))
        }!!
    }

    private fun shippingStatusOf(status: OrderStatus): ShippingStatus? = when (status) {
        OrderStatus.SHIPPED -> ShippingStatus.IN_TRANSIT
        OrderStatus.DELIVERED -> ShippingStatus.DELIVERED
        else -> null
    }

    private fun askPaymentToStart(orderId: Long, userId: Long, target: ShippingStatus?, isAdmin: Boolean): PaymentAnswer {
        if (target != ShippingStatus.IN_TRANSIT) return PaymentAnswer.NOT_ASKED
        if (orderRepository.findByIdOrNull(orderId)?.status != OrderStatus.PAID) return PaymentAnswer.NOT_ASKED
        if (!isAdmin && !orderItemRepository.existsByOrderIdAndSellerId(orderId, userId)) return PaymentAnswer.NOT_ASKED
        return try {
            val status = paymentQueryPort.findStatusAfterRunningChange(orderId)
            if (status == PAYMENT_SUCCESS) {
                PaymentAnswer.VALID
            } else {
                log.warn("결제가 유효하지 않은 주문의 배송 시작 요청: orderId={}, paymentStatus={}", orderId, status)
                PaymentAnswer.NOT_VALID
            }
        } catch (e: PaymentQueryUnavailableException) {
            log.warn("배송을 시작할 때 결제 조회 불가: {}", e.message)
            PaymentAnswer.UNAVAILABLE
        }
    }

    private fun moveByOrder(
        userId: Long,
        orderId: Long,
        target: ShippingStatus?,
        isAdmin: Boolean,
        payment: PaymentAnswer
    ): Order {
        orderRepository.lockById(orderId)
        val order = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
        if (!isAdmin && !orderItemRepository.existsByOrderIdAndSellerId(orderId, userId)) {
            throw OrderAccessDeniedException()
        }
        if (!isAdmin && order.buyerId == userId) {
            throw ShippingSelfOrderException()
        }
        if (target == null) {
            throw OrderInvalidStatusException()
        }
        val shipping = shippingOf(orderId, userId, isAdmin) ?: throw ShippingNotFoundException()
        shipping.id?.let { shippingRepository.lockOrderIdById(it) }

        moveShipping(shipping, order, target, payment)

        return order
    }

    private fun shippingOf(orderId: Long, userId: Long, isAdmin: Boolean): Shipping? =
        OrderShippings(shippingRepository.findAllByOrderIdOrderById(orderId)).coveringSeller(userId.takeUnless { isAdmin })

    private fun responseFor(shipping: Shipping, order: Order, isAdmin: Boolean): ShippingResponse =
        if (isAdmin) ShippingResponse.from(shipping) else ShippingResponse.forSeller(shipping, order.status)

    private fun moveShipping(shipping: Shipping, order: Order, status: ShippingStatus, payment: PaymentAnswer) {
        shipping.updateStatus(status)

        when (status) {
            ShippingStatus.IN_TRANSIT -> {
                requireNotFullyRefunded(shipping.orderId)
                requireStartable(shipping.orderId, payment)
                if (orderRepository.isHeldBySagaTimeout(shipping.orderId)) {
                    throw OrderInvalidStatusException()
                }
                order.updateStatus(OrderStatus.SHIPPED)
                publishShippingNotification(
                    shipping = shipping,
                    notificationType = NotificationType.SHIPPING_STARTED,
                    title = "상품이 배송 시작되었습니다",
                    content = "상품이 배송 중입니다. 운송장번호: ${shipping.trackingNumber}"
                )
            }
            ShippingStatus.DELIVERED -> {
                if (order.isRefunded()) {
                    shipping.recordDelivery(LocalDateTime.now())
                } else {
                    order.updateStatus(OrderStatus.DELIVERED)
                    shipping.recordDelivery(order.deliveredAt!!)
                }
                publishShippingNotification(
                    shipping = shipping,
                    notificationType = NotificationType.SHIPPING_DELIVERED,
                    title = "배송이 완료되었습니다",
                    content = "배송이 완료되었습니다."
                )
            }
            ShippingStatus.FAILED -> if (!order.isRefunded()) order.updateStatus(OrderStatus.PAID)
            else -> {}
        }
    }

    private fun requireNotFullyRefunded(orderId: Long) {
        if (refundRepository.existsByOrderIdAndStatusAndIsFullRefundTrueAndDeletedAtIsNull(orderId, RefundStatus.COMPLETED)) {
            throw ShippingOrderRefundedException()
        }
    }

    private fun requireStartable(orderId: Long, payment: PaymentAnswer) {
        when (payment) {
            PaymentAnswer.VALID -> requireStockConfirmed(orderId)
            PaymentAnswer.NOT_VALID -> throw ShippingPaymentNotValidException()
            PaymentAnswer.UNAVAILABLE -> {
                requireStockConfirmed(orderId)
                throw ShippingPaymentUnavailableException()
            }
            PaymentAnswer.NOT_ASKED -> throw OrderInvalidStatusException()
        }
    }

    private fun requireStockConfirmed(orderId: Long) {
        if (orderItemRepository.findByOrderId(orderId).none { it.reservationId != null }) return
        val retryAfterSeconds = stockConfirmationWindow.retryAfterSecondsIfOpen(orderId) ?: return
        throw ShippingStockNotConfirmedException(retryAfterSeconds)
    }

    private fun publishShippingNotification(
        shipping: Shipping,
        notificationType: NotificationType,
        title: String,
        content: String
    ) {
        val attemptSuffix = if (shipping.attempt > 1) "-${shipping.attempt}" else ""
        val eventId = "shipping-${notificationType.name.lowercase()}-${shipping.id}$attemptSuffix"
        val metadata = objectMapper.writeValueAsString(
            mapOf(
                "orderId" to shipping.orderId,
                "shippingId" to shipping.id!!,
                "trackingNumber" to shipping.trackingNumber,
                "carrierName" to shipping.carrierName
            )
        )

        transactionalEventPublisher.publishEvent(
            aggregateType = "Shipping",
            aggregateId = shipping.id!!.toString(),
            eventType = "${notificationType.name}NotificationRequested",
            eventData = mapOf(
                "eventId" to eventId,
                "userId" to shipping.buyerId,
                "type" to notificationType.toString(),
                "title" to title,
                "content" to content,
                "metadata" to metadata
            ),
            topic = KafkaTopics.NOTIFICATION,
            partitionKey = shipping.buyerId.toString()
        )
    }

    private fun recipientOf(order: Order, request: ShippingCreateRequest): Recipient {
        val name = request.recipientName?.trim()?.takeIf { it.isNotEmpty() }
        val phone = request.recipientPhone?.trim()?.takeIf { it.isNotEmpty() }
        val address = request.recipientAddress?.trim()?.takeIf { it.isNotEmpty() }
        order.shippingAddress?.let {
            if (name != null || phone != null || address != null) {
                throw ShippingRecipientNotAllowedException()
            }
            return Recipient(it.recipientName, it.recipientPhone, it.toRecipientAddress())
        }
        if (name == null || phone == null || address == null) {
            throw OrderShippingAddressRequiredException()
        }
        return Recipient(name, phone, address)
    }

    private class Recipient(val name: String, val phone: String, val address: String)

    private enum class PaymentAnswer { VALID, NOT_VALID, UNAVAILABLE, NOT_ASKED }

    companion object {
        private const val PAYMENT_SUCCESS = "SUCCESS"
    }
}
