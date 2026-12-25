package com.hoppingmall.user.domain

import com.hoppingmall.common.BaseEntity
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.math.BigDecimal

@Entity
@Table(
    name = "membership_pending_reverts",
    uniqueConstraints = [UniqueConstraint(name = "uk_membership_pending_reverts_event_id", columnNames = ["event_id"])],
    indexes = [Index(name = "idx_membership_pending_reverts_payment_id", columnList = "payment_id")]
)
class MembershipPendingRevert(
    @Column(name = "event_id", nullable = false)
    val eventId: String,

    @Column(nullable = false)
    val userId: Long,

    @Column(nullable = false)
    val paymentId: Long,

    @Column(nullable = false)
    val orderId: Long,

    @Column(nullable = false, precision = 15, scale = 2)
    val amount: BigDecimal
) : BaseEntity()
