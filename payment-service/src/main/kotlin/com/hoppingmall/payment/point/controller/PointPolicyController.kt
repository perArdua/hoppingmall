package com.hoppingmall.payment.point.controller

import com.hoppingmall.common.ApiResponse
import com.hoppingmall.payment.point.dto.request.PointPolicyRequest
import com.hoppingmall.payment.point.dto.response.PointPolicyResponse
import com.hoppingmall.payment.point.service.PointPolicyService
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Slice
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/point-policies")
@Tag(name = "포인트 정책")
class PointPolicyController(
    private val pointPolicyService: PointPolicyService
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun createPolicy(
        @Valid @RequestBody request: PointPolicyRequest
    ): ApiResponse<PointPolicyResponse> {
        return ApiResponse.success(pointPolicyService.createPolicy(request))
    }

    @PutMapping("/{policyId}")
    fun updatePolicy(
        @PathVariable policyId: Long,
        @Valid @RequestBody request: PointPolicyRequest
    ): ApiResponse<PointPolicyResponse> {
        return ApiResponse.success(pointPolicyService.updatePolicy(policyId, request))
    }

    @PostMapping("/{policyId}/activate")
    fun activatePolicy(
        @PathVariable policyId: Long
    ): ApiResponse<PointPolicyResponse> {
        return ApiResponse.success(pointPolicyService.activatePolicy(policyId))
    }

    @PostMapping("/{policyId}/deactivate")
    fun deactivatePolicy(
        @PathVariable policyId: Long
    ): ApiResponse<PointPolicyResponse> {
        return ApiResponse.success(pointPolicyService.deactivatePolicy(policyId))
    }

    @GetMapping
    fun getPolicies(
        @RequestParam(defaultValue = "0") @Min(0) page: Int,
        @RequestParam(defaultValue = "20") @Min(1) @Max(MAX_PAGE_SIZE) size: Int
    ): ApiResponse<Slice<PointPolicyResponse>> {
        return ApiResponse.success(pointPolicyService.getPolicies(PageRequest.of(page, size)))
    }

    @GetMapping("/current")
    fun getCurrentPolicy(): ApiResponse<PointPolicyResponse?> {
        return ApiResponse.success(pointPolicyService.getCurrentPolicy())
    }

    @GetMapping("/{policyId}")
    fun getPolicyById(
        @PathVariable policyId: Long
    ): ApiResponse<PointPolicyResponse> {
        return ApiResponse.success(pointPolicyService.getPolicyById(policyId))
    }

    companion object {
        const val MAX_PAGE_SIZE = 100L
    }
}
