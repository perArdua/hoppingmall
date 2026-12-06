package com.hoppingmall.order.refund.dto.request

import jakarta.validation.constraints.Size

data class RefundApprovalRequest(
    @field:Size(max = 255, message = "환불 거절 사유는 255자 이하여야 합니다.")
    val rejectionReason: String? = null
)
