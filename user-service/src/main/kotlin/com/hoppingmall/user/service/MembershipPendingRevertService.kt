package com.hoppingmall.user.service

import com.hoppingmall.user.domain.MembershipPendingRevert
import com.hoppingmall.user.domain.repository.MembershipPendingRevertRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

@Service
class MembershipPendingRevertService(
    private val membershipPendingRevertRepository: MembershipPendingRevertRepository
) {

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun recordIfAbsent(eventId: String, userId: Long, paymentId: Long, orderId: Long, amount: BigDecimal) {
        require(amount > BigDecimal.ZERO) { "되돌릴 금액은 0보다 커야 합니다" }
        if (membershipPendingRevertRepository.existsByEventId(eventId)) return

        membershipPendingRevertRepository.save(
            MembershipPendingRevert(
                eventId = eventId,
                userId = userId,
                paymentId = paymentId,
                orderId = orderId,
                amount = amount
            )
        )
    }
}
