package com.hoppingmall.order.internal

interface OrderCommandCaller {
    fun close(orderId: Long, trusted: Boolean = true): CallerAnswer
}

sealed interface CallerAnswer {
    data object Closed : CallerAnswer
    data object NoOrder : CallerAnswer
    data class Refused(val code: String) : CallerAnswer
    data object NotTrusted : CallerAnswer
    data object Failed : CallerAnswer
}
