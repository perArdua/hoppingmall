package com.hoppingmall.order.refund.controller

import com.hoppingmall.common.ApiResponse
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.common.page.CreationOrderSort
import com.hoppingmall.common.page.PageRequestLimits
import com.hoppingmall.idempotency.Idempotent
import com.hoppingmall.order.refund.dto.request.RefundApprovalRequest
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.response.OrderRefundsResponse
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.service.RefundCommandService
import com.hoppingmall.order.refund.service.RefundQueryService
import jakarta.validation.Valid
import org.springframework.data.domain.Slice
import org.springframework.data.domain.Sort
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/refunds")
@Tag(name = "환불")
class RefundController(
    private val refundCommandService: RefundCommandService,
    private val refundQueryService: RefundQueryService
) {

    @Idempotent(ttlHours = 24)
    @PostMapping
    fun requestRefund(
        @Valid @RequestBody request: RefundCreateRequest,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ResponseEntity<ApiResponse<RefundResponse>> {
        val buyerId = principal.getUserId()
        return ResponseEntity.ok(ApiResponse.success(refundCommandService.requestRefund(buyerId, request)))
    }

    @GetMapping("/{refundId}")
    fun getRefund(
        @PathVariable refundId: Long,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ApiResponse<RefundResponse> {
        val userId = principal.getUserId()
        return ApiResponse.success(refundQueryService.getRefund(refundId, userId, principal.isAdmin()))
    }

    @GetMapping("/my")
    fun getMyRefunds(
        @AuthenticationPrincipal principal: UserPrincipal,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "10") size: Int,
        sort: Sort
    ): ApiResponse<Slice<RefundResponse>> {
        val buyerId = principal.getUserId()
        PageRequestLimits.requireValid(page, size)
        val pageable = CreationOrderSort.pageRequest(page, size, sort)
        return ApiResponse.success(refundQueryService.getMyRefunds(buyerId, pageable))
    }

    @GetMapping("/orders/{orderId}")
    fun getOrderRefunds(
        @PathVariable orderId: Long,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ApiResponse<OrderRefundsResponse> {
        return ApiResponse.success(refundQueryService.getOrderRefunds(orderId, principal.getUserId()))
    }

    @GetMapping("/seller")
    fun getSellerRefunds(
        @AuthenticationPrincipal principal: UserPrincipal,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "10") size: Int,
        sort: Sort
    ): ApiResponse<Slice<RefundResponse>> {
        val sellerId = principal.getUserId()
        PageRequestLimits.requireValid(page, size)
        val pageable = CreationOrderSort.pageRequest(page, size, sort)
        return ApiResponse.success(refundQueryService.getSellerRefunds(sellerId, pageable))
    }

    @Idempotent(ttlHours = 24)
    @PatchMapping("/{refundId}/approve")
    fun approveRefund(
        @PathVariable refundId: Long,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ResponseEntity<ApiResponse<RefundResponse>> {
        val approverId = principal.getUserId()
        return ResponseEntity.ok(ApiResponse.success(refundCommandService.approveRefund(refundId, approverId, principal.isAdmin())))
    }

    @Idempotent(ttlHours = 24)
    @PatchMapping("/{refundId}/reject")
    fun rejectRefund(
        @PathVariable refundId: Long,
        @Valid @RequestBody request: RefundApprovalRequest,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ResponseEntity<ApiResponse<RefundResponse>> {
        val approverId = principal.getUserId()
        return ResponseEntity.ok(ApiResponse.success(refundCommandService.rejectRefund(refundId, approverId, request, principal.isAdmin())))
    }

    private fun UserPrincipal.isAdmin(): Boolean = getRole() == ADMIN_ROLE

    companion object {
        private const val ADMIN_ROLE = "ADMIN"
    }
}
