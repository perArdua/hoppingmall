package com.hoppingmall.order.port

import java.math.BigDecimal

interface PaymentQueryPort {
    fun findByOrderId(orderId: Long): PaymentInfo?
    fun findByOrderIdOrThrowIfUnavailable(orderId: Long): PaymentInfo?
    fun findById(paymentId: Long): PaymentInfo?
    fun findStatusAfterRunningChange(orderId: Long): String?
}

data class PaymentInfo(
    val id: Long,
    val orderId: Long,
    val amount: BigDecimal,
    val pointAmount: BigDecimal,
    val couponId: Long?,
    val status: String
) {
    fun isSuccess(): Boolean = status == "SUCCESS"
}
