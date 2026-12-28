package com.hoppingmall.payment.internal

interface PaymentCommandCaller {
    fun cancelByOrder(orderId: Long): CallerAnswer
}

sealed interface CallerAnswer {
    data object Cancelled : CallerAnswer
    data object NoPayment : CallerAnswer
    data class Refused(val code: String) : CallerAnswer
    data object Failed : CallerAnswer
}
