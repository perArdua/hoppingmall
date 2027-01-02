package com.hoppingmall.order.order.domain

import com.hoppingmall.common.BaseEntity
import com.hoppingmall.common.EnumNameConverter
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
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

    @Convert(converter = OrderStatusConverter::class)
    @Column(nullable = false, length = 32)
    var status: OrderStatus = OrderStatus.CREATED,

    @Column(nullable = false, precision = 10, scale = 2)
    val totalAmount: BigDecimal
) : BaseEntity() {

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
        val allowed = allowedTransitions[this.status] ?: emptySet()
        if (newStatus !in allowed) {
            throw OrderInvalidStatusException(this.status)
        }
        this.status = newStatus
        if (newStatus == OrderStatus.DELIVERED) {
            deliveredAt = LocalDateTime.now()
        }
    }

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
            throw OrderInvalidStatusException()
        }
        this.status = OrderStatus.REFUNDED
    }

    fun isRefundable(): Boolean = status in refundableStatuses

    fun isTerminalBefore(updatedBefore: LocalDateTime, deliveredBefore: LocalDateTime): Boolean =
        (status in TERMINAL_STATUSES && updatedAt?.isBefore(updatedBefore) == true) ||
            (status == OrderStatus.DELIVERED && isRefundWindowClosed(deliveredBefore))

    fun isCancelled(): Boolean = status == OrderStatus.CANCELLED

    fun isRefunded(): Boolean = status == OrderStatus.REFUNDED
}

class OrderStatusConverter : EnumNameConverter<OrderStatus>(OrderStatus::class.java)
