package com.hoppingmall.order.order.domain

import com.hoppingmall.common.BaseEntity
import com.hoppingmall.common.EnumNameConverter
import com.hoppingmall.order.order.enum.OrderCancelReason
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.shipping.domain.OrderParcels
import jakarta.persistence.*
import java.math.BigDecimal
import java.time.LocalDateTime

@Entity
@Table(
    name = "orders",
    indexes = [
        Index(name = "idx_orders_buyer_id", columnList = "buyerId"),
        Index(name = "idx_orders_status_updated_at", columnList = "status, updatedAt")
    ]
)
class Order private constructor(
    @Column(nullable = false)
    val buyerId: Long,

    @Column(nullable = false, precision = 10, scale = 2)
    val totalAmount: BigDecimal
) : BaseEntity() {

    @Convert(converter = OrderStatusConverter::class)
    @Column(nullable = false, length = 32)
    var status: OrderStatus = OrderStatus.CREATED
        private set

    @Convert(converter = OrderCancelReasonConverter::class)
    @Column(length = 32)
    var cancelReason: OrderCancelReason? = null
        private set

    @Column(nullable = false)
    var cancelRetryCount: Int = 0

    @Column
    var deliveredAt: LocalDateTime? = null
        private set

    @Embedded
    var shippingAddress: OrderShippingAddress? = null
        private set

    companion object {
        val MAX_TOTAL_AMOUNT: BigDecimal = BigDecimal("99999999.99")

        private val allowedTransitions: Map<OrderStatus, Set<OrderStatus>> = mapOf(
            OrderStatus.CREATED to setOf(OrderStatus.PAYING, OrderStatus.CANCELLED),
            OrderStatus.PAYING to setOf(OrderStatus.PAID, OrderStatus.CANCELLED),
            OrderStatus.PAID to setOf(OrderStatus.SHIPPED, OrderStatus.CANCEL_REQUESTED),
            OrderStatus.CANCEL_REQUESTED to setOf(OrderStatus.CANCELLED, OrderStatus.CANCEL_FAILED),
            OrderStatus.SHIPPED to setOf(OrderStatus.DELIVERED, OrderStatus.PAID),
            OrderStatus.DELIVERED to emptySet(),
            OrderStatus.CANCELLED to emptySet(),
            OrderStatus.CANCEL_FAILED to setOf(OrderStatus.CANCEL_REQUESTED),
            OrderStatus.REFUNDED to emptySet()
        )

        private val refundableStatuses: Set<OrderStatus> = setOf(OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED)

        private val shippingStatuses: Set<OrderStatus> = setOf(OrderStatus.PAID, OrderStatus.SHIPPED)

        val TERMINAL_STATUSES: Set<OrderStatus> =
            allowedTransitions.filterValues { it.isEmpty() }.keys - refundableStatuses

        fun create(
            buyerId: Long,
            totalAmount: BigDecimal,
            shippingAddress: OrderShippingAddress? = null
        ): Order =
            Order(
                buyerId = buyerId,
                totalAmount = totalAmount
            ).also { it.shippingAddress = shippingAddress }
    }

    fun updateStatus(newStatus: OrderStatus) {
        require(newStatus != OrderStatus.CANCELLED) { "주문 취소는 이유를 받는 cancel로만 함" }
        moveTo(newStatus)
    }

    fun cancel(reason: OrderCancelReason) {
        moveTo(OrderStatus.CANCELLED)
        cancelReason = reason
    }

    private fun moveTo(newStatus: OrderStatus) {
        val allowed = allowedTransitions[this.status] ?: emptySet()
        if (newStatus !in allowed) {
            throw OrderInvalidStatusException(this.status)
        }
        this.status = newStatus
        if (newStatus == OrderStatus.DELIVERED) {
            deliveredAt = LocalDateTime.now()
        }
    }

    fun followShippings(parcels: OrderParcels) {
        if (status !in shippingStatuses) return
        status = parcels.orderStatus() ?: return
        if (status == OrderStatus.DELIVERED) {
            deliveredAt = parcels.lastArrivedAt() ?: LocalDateTime.now()
        }
    }

    fun isShippable(): Boolean = status in shippingStatuses

    fun autoCancelAt(payingTimeoutMinutes: Long): LocalDateTime? =
        if (status == OrderStatus.PAYING) updatedAt?.plusMinutes(payingTimeoutMinutes) else null

    fun isRefundWindowClosed(deliveredBefore: LocalDateTime): Boolean =
        deliveredAt?.isBefore(deliveredBefore) == true

    fun requestCancellation() {
        updateStatus(OrderStatus.CANCEL_REQUESTED)
        cancelRetryCount = 0
    }

    fun recordCancellationRetry() {
        if (status != OrderStatus.CANCEL_REQUESTED) {
            throw OrderInvalidStatusException()
        }
        cancelRetryCount += 1
    }

    fun isCancellable(): Boolean {
        val allowed = allowedTransitions[this.status] ?: emptySet()
        return OrderStatus.CANCELLED in allowed || OrderStatus.CANCEL_REQUESTED in allowed
    }

    fun completeRefund() {
        if (status !in refundableStatuses) {
            throw OrderInvalidStatusException(status)
        }
        this.status = OrderStatus.REFUNDED
    }

    fun isTerminalBefore(updatedBefore: LocalDateTime, deliveredBefore: LocalDateTime): Boolean =
        (status in TERMINAL_STATUSES && updatedAt?.isBefore(updatedBefore) == true) ||
            (status == OrderStatus.DELIVERED && isRefundWindowClosed(deliveredBefore))

    fun isCancelled(): Boolean = status == OrderStatus.CANCELLED

    fun isRefunded(): Boolean = status == OrderStatus.REFUNDED
}

class OrderStatusConverter : EnumNameConverter<OrderStatus>(OrderStatus::class.java)

class OrderCancelReasonConverter : EnumNameConverter<OrderCancelReason>(OrderCancelReason::class.java)
