package com.hoppingmall.payment.payment.controller

import com.hoppingmall.common.ApiResponse
import com.hoppingmall.common.page.CreationOrderSort
import com.hoppingmall.idempotency.Idempotent
import com.hoppingmall.payment.payment.dto.request.PaymentRequest
import com.hoppingmall.payment.payment.dto.response.PaymentResponse
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentQueryService
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.springframework.data.domain.Sort
import org.springframework.data.domain.Slice
import com.hoppingmall.common.UserPrincipal
import org.springframework.security.core.annotation.AuthenticationPrincipal
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/payments")
@Tag(name = "결제")
class PaymentController(
    private val paymentCommandService: PaymentCommandService,
    private val paymentQueryService: PaymentQueryService
) {

    @PostMapping
    @Idempotent(ttlHours = 24)
    fun processPayment(
        @Valid @RequestBody paymentRequest: PaymentRequest,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ResponseEntity<ApiResponse<PaymentResponse>> {
        val userId = principal.getUserId()
        val paymentResponse = paymentCommandService.processPayment(paymentRequest, userId)
        return ResponseEntity.ok(ApiResponse.success(paymentResponse))
    }

    @GetMapping("/{paymentId}")
    fun getPaymentById(
        @PathVariable paymentId: Long,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ApiResponse<PaymentResponse> {
        val userId = principal.getUserId()
        val paymentResponse = paymentQueryService.getPaymentById(paymentId, userId)
        return ApiResponse.success(paymentResponse)
    }

    @GetMapping
    fun getMyPayments(
        @AuthenticationPrincipal principal: UserPrincipal,
        @RequestParam(defaultValue = "0") @Min(0) page: Int,
        @RequestParam(defaultValue = "10") @Min(1) @Max(MAX_PAGE_SIZE) size: Int,
        sort: Sort
    ): ApiResponse<Slice<PaymentResponse>> {
        val userId = principal.getUserId()
        val pageable = CreationOrderSort.pageRequest(page, size, sort)
        val payments = paymentQueryService.getPaymentsByUserId(userId, pageable)
        return ApiResponse.success(payments)
    }

    @GetMapping("/order/{orderId}")
    fun getPaymentsByOrderId(
        @PathVariable orderId: Long,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ApiResponse<List<PaymentResponse>> {
        val userId = principal.getUserId()
        val payments = paymentQueryService.getPaymentsByOrderId(orderId, userId)
        return ApiResponse.success(payments)
    }

    @PostMapping("/{paymentId}/cancel")
    @Idempotent(ttlHours = 24)
    fun cancelPayment(
        @PathVariable paymentId: Long,
        @AuthenticationPrincipal principal: UserPrincipal
    ): ResponseEntity<ApiResponse<PaymentResponse>> {
        val userId = principal.getUserId()
        val paymentResponse = paymentCommandService.cancelPayment(paymentId, userId)
        return ResponseEntity.ok(ApiResponse.success(paymentResponse))
    }

    companion object {
        const val MAX_PAGE_SIZE = 100L
    }
}
