package com.hoppingmall.user.service

import com.hoppingmall.user.dto.response.MembershipResponse
import java.math.BigDecimal

interface MembershipCommandService {
    fun createMembership(userId: Long): MembershipResponse
    fun lockMembership(userId: Long)
    fun addPurchaseAmount(userId: Long, amount: BigDecimal): MembershipResponse
    fun revertPurchaseAmount(userId: Long, amount: BigDecimal): MembershipResponse
}
