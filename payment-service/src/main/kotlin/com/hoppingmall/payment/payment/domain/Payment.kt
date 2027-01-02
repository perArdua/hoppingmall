package com.hoppingmall.payment.payment.domain

import com.hoppingmall.common.BaseEntity
import com.hoppingmall.common.EnumNameConverter
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.exception.PaymentInvalidStateException
import jakarta.persistence.*
import java.math.BigDecimal
import java.time.LocalDateTime

@Entity
@Table(
    name = "payments",
    indexes = [
        Index(name = "idx_payments_user_id", columnList = "userId"),
        Index(name = "idx_payments_order_id", columnList = "orderId"),
        Index(name = "idx_payments_status_created_at", columnList = "status, created_at")
    ],
    uniqueConstraints = [UniqueConstraint(name = "uk_payments_active_order_id", columnNames = ["active_order_id"])]
)
class Payment private constructor(
    @Column(nullable = false)
    val orderId: Long,

    @Column(nullable = false)
    val userId: Long,

    @Column(nullable = false, precision = 10, scale = 2)
    val amount: BigDecimal,

    @Convert(converter = PaymentMethodConverter::class)
    @Column(nullable = false, length = 32)
    val method: PaymentMethod,

    @Convert(converter = PaymentStatusConverter::class)
    @Column(nullable = false, length = 32)
    var status: PaymentStatus = PaymentStatus.PENDING,

    @Column(nullable = false, precision = 10, scale = 2)
    val pointAmount: BigDecimal = BigDecimal.ZERO,

    @Column(unique = true)
    var transactionId: String? = null,

    @Column
    var errorMessage: String? = null,

    @Column
    var completedAt: LocalDateTime? = null,

    @Column
    val couponId: Long? = null,

    @Column(precision = 10, scale = 2)
    val couponDiscountAmount: BigDecimal = BigDecimal.ZERO
) : BaseEntity() {

    @Column(name = "active_order_id")
    var activeOrderId: Long? = orderId
        private set

    @Column(name = "refunded_amount", precision = 10, scale = 2, insertable = false, updatable = false)
    val refundedAmount: BigDecimal? = null

    fun membershipCancelRevertAmount(): BigDecimal =
        amount.subtract(refundedAmount ?: BigDecimal.ZERO).max(BigDecimal.ZERO)

    companion object {
        private val allowedTransitions: Map<PaymentStatus, Set<PaymentStatus>> = mapOf(
            PaymentStatus.PENDING to setOf(PaymentStatus.SUCCESS, PaymentStatus.FAILED),
            PaymentStatus.SUCCESS to setOf(PaymentStatus.CANCELLED, PaymentStatus.REFUNDED),
            PaymentStatus.FAILED to emptySet(),
            PaymentStatus.CANCELLED to emptySet(),
            PaymentStatus.REFUNDED to emptySet()
        )

        fun create(
            orderId: Long,
            userId: Long,
            amount: BigDecimal,
            method: PaymentMethod,
            pointAmount: BigDecimal = BigDecimal.ZERO,
            couponId: Long? = null,
            couponDiscountAmount: BigDecimal = BigDecimal.ZERO
        ): Payment =
            Payment(
                orderId = orderId,
                userId = userId,
                amount = amount,
                method = method,
                pointAmount = pointAmount,
                couponId = couponId,
                couponDiscountAmount = couponDiscountAmount
            )
    }

    fun copy(): Payment {
        return Payment(
            orderId = this.orderId,
            userId = this.userId,
            amount = this.amount,
            method = this.method,
            pointAmount = this.pointAmount,
            couponId = this.couponId,
            couponDiscountAmount = this.couponDiscountAmount
        ).apply {
            this.status = this@Payment.status
            this.transactionId = this@Payment.transactionId
            this.errorMessage = this@Payment.errorMessage
            this.completedAt = this@Payment.completedAt
            this.activeOrderId = this@Payment.activeOrderId
        }
    }

    fun updateStatus(
        newStatus: PaymentStatus,
        transactionId: String? = null,
        completedAt: LocalDateTime? = null,
        errorMessage: String? = null
    ) {
        validateTransition(newStatus)
        this.status = newStatus
        this.transactionId = transactionId
        this.completedAt = completedAt
        this.errorMessage = errorMessage
        if (newStatus == PaymentStatus.FAILED) {
            this.activeOrderId = null
        }
    }

    private fun validateTransition(newStatus: PaymentStatus) {
        val allowed = allowedTransitions[this.status] ?: emptySet()
        if (newStatus !in allowed) {
            throw PaymentInvalidStateException(this.status)
        }
    }

    fun isCancellable(): Boolean = PaymentStatus.CANCELLED in (allowedTransitions[status] ?: emptySet())

    fun isPending(): Boolean = status == PaymentStatus.PENDING

    fun isCancelled(): Boolean = status == PaymentStatus.CANCELLED

    fun isSuccess(): Boolean = status == PaymentStatus.SUCCESS

    fun isFailed(): Boolean = status == PaymentStatus.FAILED

    fun isZeroAmount(): Boolean = amount.signum() == 0
}

class PaymentMethodConverter : EnumNameConverter<PaymentMethod>(PaymentMethod::class.java)

class PaymentStatusConverter : EnumNameConverter<PaymentStatus>(PaymentStatus::class.java)
