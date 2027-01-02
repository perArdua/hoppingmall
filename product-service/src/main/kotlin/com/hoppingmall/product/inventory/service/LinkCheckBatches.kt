package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.ExpiredReservation

class LinkCheckBatches(private val maxSize: Int) {

    var resumeAfter: ExpiredReservation? = null
        private set

    private var limits: Map<Long, Int> = emptyMap()
    private var limitsForNextPass: MutableMap<Long, Int> = mutableMapOf()

    fun nextOf(waiting: List<ExpiredReservation>): List<ExpiredReservation> {
        var limit = maxSize
        val size = waiting.withIndex().takeWhile { (index, reservation) ->
            limit = minOf(limit, limits[reservation.id] ?: maxSize)
            index < limit
        }.size
        return waiting.take(size)
    }

    fun answered(asked: List<ExpiredReservation>) {
        resumeAfter = asked.last()
    }

    fun failed(asked: List<ExpiredReservation>) {
        val half = (asked.size / 2).coerceAtLeast(1)
        asked.forEach { limitsForNextPass[it.id] = half }
        resumeAfter = asked.last()
    }

    fun restart() {
        resumeAfter = null
        limits = limitsForNextPass
        limitsForNextPass = mutableMapOf()
    }
}
