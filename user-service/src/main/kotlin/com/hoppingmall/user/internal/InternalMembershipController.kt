package com.hoppingmall.user.internal

import com.hoppingmall.user.domain.enums.MembershipGrade
import com.hoppingmall.user.domain.repository.MembershipRepository
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/internal/api/v1")
class InternalMembershipController(
    private val membershipRepository: MembershipRepository
) {

    @GetMapping("/memberships/by-user/{userId}")
    fun getMembershipDiscount(@PathVariable userId: Long): ResponseEntity<InternalMembershipDiscountResponse> {
        val grade = membershipRepository.findByUserId(userId)?.grade ?: MembershipGrade.BRONZE
        return ResponseEntity.ok(InternalMembershipDiscountResponse.of(grade))
    }
}
