package com.hoppingmall.order.grpc

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.devh.boot.grpc.server.service.GrpcService
import com.hoppingmall.order.internal.InternalOrderQueryService
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.shipping.domain.OrderShippings
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import org.springframework.data.repository.findByIdOrNull
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

@GrpcService
class GrpcOrderQueryService(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val shippingRepository: ShippingRepository,
    private val internalOrderQueryService: InternalOrderQueryService
) : OrderQueryServiceGrpcKt.OrderQueryServiceCoroutineImplBase() {

    override suspend fun findOrderItemsByOrderId(request: OrderIdRequest): OrderItemListResponse {
        val orderItems = orderItemRepository.findByOrderId(request.orderId)
        return orderItemListResponse {
            items += orderItems.map { item ->
                orderItemResponse {
                    id = item.id!!
                    orderId = item.orderId
                    sellerId = item.sellerId
                    productId = item.productId
                    productName = item.productName
                    productPrice = item.productPrice.toPlainString()
                    quantity = item.quantity
                    totalPrice = item.totalPrice.toPlainString()
                }
            }
        }
    }

    override suspend fun isDelivered(request: DeliveredCheckRequest): DeliveredResponse {
        val order = orderRepository.findByIdOrNull(request.orderId)
        if (order == null || order.buyerId != request.buyerId) {
            return deliveredResponse { delivered = false }
        }
        val shippings = OrderShippings(shippingRepository.findAllByOrderIdOrderById(request.orderId))
        if (request.hasOrderItemId()) {
            val item = orderItemRepository.findByIdOrNull(request.orderItemId)
            return deliveredResponse {
                delivered = item != null && item.orderId == request.orderId && shippings.hasArrivedFrom(item.sellerId)
            }
        }
        val sellerIds = orderItemRepository.findByOrderId(request.orderId).map { it.sellerId }.distinct()
        return deliveredResponse {
            delivered = shippings.isEveryDelivered() && sellerIds.all { shippings.hasArrivedFrom(it) }
        }
    }

    override suspend fun findOrderItemById(request: OrderItemIdRequest): OrderItemResponse {
        val item = orderItemRepository.findByIdOrNull(request.orderItemId)
            ?: throw StatusException(Status.NOT_FOUND.withDescription("OrderItem not found: ${request.orderItemId}"))
        val orderBuyerId = orderRepository.findByIdOrNull(item.orderId)?.buyerId
        return orderItemResponse {
            id = item.id!!
            orderId = item.orderId
            sellerId = item.sellerId
            productId = item.productId
            productName = item.productName
            productPrice = item.productPrice.toPlainString()
            quantity = item.quantity
            totalPrice = item.totalPrice.toPlainString()
            orderBuyerId?.let { buyerId = it }
        }
    }

    override suspend fun getOrderSummary(request: OrderIdRequest): OrderSummaryResponse {
        val order = withContext(Dispatchers.IO) { internalOrderQueryService.findOrderSummary(request.orderId) }
            ?: throw StatusException(Status.NOT_FOUND.withDescription("Order not found: ${request.orderId}"))
        return orderSummaryResponse {
            orderId = order.orderId
            buyerId = order.buyerId
            totalAmount = order.totalAmount.toPlainString()
            status = order.status
        }
    }

    override suspend fun checkOrdersTerminal(request: TerminalCheckRequest): TerminalCheckResponse {
        requireArgument(request.reservationIdsCount <= InternalOrderQueryService.MAX_TERMINAL_CHECK_RESERVATION_IDS) {
            "reservation_ids must not exceed ${InternalOrderQueryService.MAX_TERMINAL_CHECK_RESERVATION_IDS}: ${request.reservationIdsCount}"
        }
        val reservations = withContext(Dispatchers.IO) {
            internalOrderQueryService.checkTerminal(request.reservationIdsList)
        }
        return terminalCheckResponse {
            terminalReservationIds += reservations.terminal
            cancelledReservationIds += reservations.cancelled
        }
    }

    override suspend fun findDeliveredItemsBySellerAndPeriod(request: SellerPeriodRequest): OrderItemListResponse {
        val sellerUserId = sellerUserId(request)
        val periodStart = periodTime("period_start", request.periodStart)
        val periodEnd = periodTime("period_end", request.periodEnd)
        val deliveredItems = withContext(Dispatchers.IO) {
            internalOrderQueryService.findDeliveredItems(sellerUserId, periodStart, periodEnd)
        }
        return orderItemListResponse {
            items += deliveredItems.map { item ->
                orderItemResponse {
                    id = item.id!!
                    orderId = item.orderId
                    sellerId = item.sellerId
                    productId = item.productId
                    productName = item.productName
                    productPrice = item.productPrice.toPlainString()
                    quantity = item.quantity
                    totalPrice = item.totalPrice.toPlainString()
                }
            }
        }
    }

    override suspend fun findCompletedRefundsBySellerAndPeriod(request: SellerPeriodRequest): CompletedRefundListResponse {
        val sellerUserId = sellerUserId(request)
        val periodStart = periodTime("period_start", request.periodStart)
        val periodEnd = periodTime("period_end", request.periodEnd)
        val completedRefunds = withContext(Dispatchers.IO) {
            internalOrderQueryService.findCompletedRefunds(sellerUserId, periodStart, periodEnd)
        }
        return completedRefundListResponse {
            refunds += completedRefunds.map { refund ->
                completedRefundResponse {
                    refundId = refund.refundId
                    refundAmount = refund.saleAmount.toPlainString()
                    returnShippingFee = refund.returnShippingFee.toPlainString()
                }
            }
        }
    }

    private fun sellerUserId(request: SellerPeriodRequest): Long {
        requireArgument(request.sellerUserId > 0) { "seller_user_id must be positive: ${request.sellerUserId}" }
        return request.sellerUserId
    }

    private fun periodTime(field: String, value: String): LocalDateTime =
        try {
            LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        } catch (e: DateTimeParseException) {
            throw StatusException(
                Status.INVALID_ARGUMENT.withDescription("$field must be an ISO local date-time: '$value'").withCause(e)
            )
        }

    private inline fun requireArgument(valid: Boolean, description: () -> String) {
        if (!valid) throw StatusException(Status.INVALID_ARGUMENT.withDescription(description()))
    }
}
