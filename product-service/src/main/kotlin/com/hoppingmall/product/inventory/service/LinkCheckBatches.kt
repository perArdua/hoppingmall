package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.ExpiredReservation

class LinkCheckBatches(private val maxSize: Int) {

    var size: Int = maxSize
        private set

    var resumeAfter: ExpiredReservation? = null
        private set

    fun answered(asked: List<ExpiredReservation>) {
        size = (size * 2).coerceAtMost(maxSize)
        resumeAfter = asked.last()
    }

    fun failed(asked: List<ExpiredReservation>) {
        size = (asked.size / 2).coerceAtLeast(1)
        resumeAfter = asked.last()
    }

    fun restart() {
        resumeAfter = null
    }
}
