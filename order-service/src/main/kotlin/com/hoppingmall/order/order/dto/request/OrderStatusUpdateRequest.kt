package com.hoppingmall.order.order.dto.request

import com.hoppingmall.order.order.enum.OrderStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull

data class OrderStatusUpdateRequest(
    @field:NotNull(message = "주문 상태는 필수입니다")
    val status: OrderStatus,

    @field:Schema(description = "관리자가 판매자가 여럿인 주문의 배송을 바꿀 때 누구의 배송인지 적는다. 판매자가 보낸 값은 쓰지 않는다.")
    val sellerId: Long? = null
)
