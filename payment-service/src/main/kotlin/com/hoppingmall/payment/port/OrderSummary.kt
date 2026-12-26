package com.hoppingmall.payment.port

import java.math.BigDecimal

data class OrderSummary(
    val orderId: Long,
    val buyerId: Long,
    val totalAmount: BigDecimal,
    val status: String
) {
    fun isAwaitingPayment(): Boolean = status == AWAITING_PAYMENT_STATUS

    companion object {
        private const val AWAITING_PAYMENT_STATUS = "PAYING"
    }
}
