package com.hoppingmall.product.internal

import java.time.Duration

interface InventoryCommandCaller {
    fun reserve(items: List<Pair<Long, Int>>, requestKey: String? = null, budget: Duration? = null): CallerAnswer
    fun confirm(reservationIds: List<String>): CallerAnswer
    fun cancel(reservationIds: List<String>): CallerAnswer
    fun cancelConfirmed(reservationIds: List<String>): CallerAnswer
    fun increase(productId: Long, quantity: Int, requestKey: String?): CallerAnswer
}

sealed interface CallerAnswer {
    data class Reserved(val reservationIds: Map<Long, String>) : CallerAnswer
    data class Confirmed(val confirmed: Boolean) : CallerAnswer
    data object Done : CallerAnswer
    data class Refused(val code: String) : CallerAnswer
    data object Failed : CallerAnswer
}
