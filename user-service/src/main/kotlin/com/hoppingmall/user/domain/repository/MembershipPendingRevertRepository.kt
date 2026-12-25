package com.hoppingmall.user.domain.repository

import com.hoppingmall.user.domain.MembershipPendingRevert
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository

@Repository
interface MembershipPendingRevertRepository : JpaRepository<MembershipPendingRevert, Long> {
    fun existsByEventId(eventId: String): Boolean

    fun findByPaymentIdOrderByIdAsc(paymentId: Long): List<MembershipPendingRevert>

    fun deleteByEventId(eventId: String): Long
}
