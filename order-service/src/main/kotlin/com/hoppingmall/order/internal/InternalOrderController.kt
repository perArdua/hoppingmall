package com.hoppingmall.order.internal

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import com.hoppingmall.common.ApiResponse
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.refund.config.RefundPolicyProperties
import com.hoppingmall.order.refund.domain.RefundDeadline
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundException
import com.hoppingmall.order.refund.exception.code.RefundErrorCode
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.enum.ShippingStatus
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime

@RestController
@RequestMapping("/internal/api/v1")
class InternalOrderController(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val shippingRepository: ShippingRepository,
    private val refundItemRepository: RefundItemRepository,
    private val refundRepository: RefundRepository
) {

    @Value("\${order.terminal.retention-days:30}")
    private var terminalRetentionDays: Long = 30

    @Autowired(required = false)
    private var refundPolicy: RefundPolicyProperties = RefundPolicyProperties()

    @GetMapping("/orders/{orderId}")
    fun getOrder(@PathVariable orderId: Long): ResponseEntity<ApiResponse<OrderSummaryResponse>> {
        val order = orderRepository.findByIdOrNull(orderId) ?: throw OrderNotFoundException()
        return ResponseEntity.ok(ApiResponse.success(OrderSummaryResponse(
            orderId = order.id!!,
            buyerId = order.buyerId,
            totalAmount = order.totalAmount.setScale(2, RoundingMode.HALF_UP),
            status = order.status.name
        )))
    }

    @GetMapping("/orders/{orderId}/items")
    fun getOrderItems(@PathVariable orderId: Long): ResponseEntity<List<OrderItemResponse>> {
        val items = orderItemRepository.findByOrderId(orderId)
        return ResponseEntity.ok(items.map { item ->
            OrderItemResponse(
                id = item.id!!,
                orderId = item.orderId,
                sellerId = item.sellerId,
                productId = item.productId,
                productName = item.productName,
                productPrice = item.productPrice,
                quantity = item.quantity,
                totalPrice = item.totalPrice
            )
        })
    }

    @GetMapping("/order-items/{orderItemId}")
    fun getOrderItem(@PathVariable orderItemId: Long): ResponseEntity<OrderItemResponse> {
        val item = orderItemRepository.findByIdOrNull(orderItemId)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(OrderItemResponse(
            id = item.id!!,
            orderId = item.orderId,
            sellerId = item.sellerId,
            productId = item.productId,
            productName = item.productName,
            productPrice = item.productPrice,
            quantity = item.quantity,
            totalPrice = item.totalPrice,
            buyerId = orderRepository.findByIdOrNull(item.orderId)?.buyerId
        ))
    }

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

    @GetMapping("/orders/{orderId}/delivered")
    fun isDelivered(@PathVariable orderId: Long, @RequestParam buyerId: Long): ResponseEntity<Boolean> {
        val order = orderRepository.findByIdOrNull(orderId)
            ?: return ResponseEntity.ok(false)
        if (order.buyerId != buyerId) return ResponseEntity.ok(false)
        val shipping = shippingRepository.findByOrderId(orderId)
        return ResponseEntity.ok(shipping?.status == ShippingStatus.DELIVERED)
    }

    /**
     * 정산용 배송 완료 주문 항목. 기간의 뜻은 [SettlementPeriod]를 따른다:
     * `startDate`·`endDate`는 오프셋 없는 한국 시각(Asia/Seoul) 벽시계, 기간은 `[startDate, endDate)`.
     */
    @GetMapping("/order-items/delivered")
    fun getDeliveredOrderItems(
        @RequestParam sellerId: Long,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) startDate: LocalDateTime,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) endDate: LocalDateTime
    ): ResponseEntity<List<OrderItemResponse>> {
        val items = orderItemRepository.findDeliveredItemsBySellerAndPeriod(
            sellerId,
            SettlementPeriod.toApplicationTime(startDate),
            SettlementPeriod.toApplicationTime(endDate)
        )
        return ResponseEntity.ok(items.map { item ->
            OrderItemResponse(
                id = item.id!!,
                orderId = item.orderId,
                sellerId = item.sellerId,
                productId = item.productId,
                productName = item.productName,
                productPrice = item.productPrice,
                quantity = item.quantity,
                totalPrice = item.totalPrice
            )
        })
    }

    /**
     * 정산용 완료 환불(차감). 기간의 뜻은 [SettlementPeriod]를 따른다:
     * `startDate`·`endDate`는 오프셋 없는 한국 시각(Asia/Seoul) 벽시계, 기간은 `[startDate, endDate)`.
     */
    @GetMapping("/refunds/completed")
    fun getCompletedRefunds(
        @RequestParam sellerId: Long,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) startDate: LocalDateTime,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) endDate: LocalDateTime
    ): ResponseEntity<List<RefundResponse>> {
        val refunds = refundItemRepository.findSettlementRefundsBySellerAndPeriod(
            sellerId,
            SettlementPeriod.toApplicationTime(startDate),
            SettlementPeriod.toApplicationTime(endDate)
        )
        return ResponseEntity.ok(refunds.map { refund ->
            RefundResponse(
                id = refund.refundId,
                refundAmount = refund.saleAmount
            )
        })
    }

    @PostMapping("/orders/terminal-check")
    fun terminalCheck(@Valid @RequestBody request: TerminalCheckRequest): ResponseEntity<ApiResponse<TerminalCheckResponse>> {
        val reservationIds = request.reservationIds.orEmpty().distinct()
        if (reservationIds.isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(TerminalCheckResponse(emptyList(), emptyList())))
        }
        val items = orderItemRepository.findByReservationIdIn(reservationIds)
        val orders = orderRepository.findAllById(items.map { it.orderId }.distinct()).associateBy { it.id!! }
        val now = LocalDateTime.now()
        val updatedBefore = now.minusDays(terminalRetentionDays)
        val deliveredBefore = RefundDeadline(refundPolicy).allWindowsClosedBefore(now.toLocalDate(), terminalRetentionDays)
        val terminal = items
            .groupBy { it.reservationId!! }
            .filterValues { held ->
                held.all { orders[it.orderId]?.isTerminalBefore(updatedBefore, deliveredBefore) == true }
            }
            .toSortedMap()
        val cancelledReservationIds = terminal
            .filterValues { held -> held.any { orders[it.orderId]?.isCancelled() == true } }
            .keys
            .toList()
        return ResponseEntity.ok(ApiResponse.success(TerminalCheckResponse(terminal.keys.toList(), cancelledReservationIds)))
    }

    data class TerminalCheckRequest(
        @field:NotNull(message = "reservation_ids는 필수입니다")
        @field:Size(max = MAX_TERMINAL_CHECK_RESERVATION_IDS, message = "reservation_ids는 최대 500개입니다")
        val reservationIds: List<String>?
    )

    data class TerminalCheckResponse(
        val terminalReservationIds: List<String>,
        val cancelledReservationIds: List<String>
    )

    data class OrderItemResponse(
        val id: Long,
        val orderId: Long,
        val sellerId: Long,
        val productId: Long,
        val productName: String,
        val productPrice: BigDecimal,
        val quantity: Int,
        val totalPrice: BigDecimal,
        val buyerId: Long? = null
    )

    @JsonNaming(PropertyNamingStrategies.LowerCamelCaseStrategy::class)
    data class OrderSummaryResponse(
        val orderId: Long,
        val buyerId: Long,
        val totalAmount: BigDecimal,
        val status: String
    )

    data class RefundResponse(
        val id: Long,
        val refundAmount: BigDecimal
    )

    companion object {
        const val MAX_TERMINAL_CHECK_RESERVATION_IDS = 500
    }
}
