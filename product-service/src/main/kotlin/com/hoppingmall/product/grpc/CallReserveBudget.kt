package com.hoppingmall.product.grpc

import com.hoppingmall.product.inventory.service.ReserveDeadline
import io.grpc.Deadline
import java.util.concurrent.TimeUnit

object CallReserveBudget {
    const val RESPONSE_MARGIN_MS = 1_000L

    fun endOf(callDeadline: Deadline, now: Long = System.currentTimeMillis()): Long =
        now + callDeadline.timeRemaining(TimeUnit.MILLISECONDS) - RESPONSE_MARGIN_MS

    fun <T> within(callDeadline: Deadline?, block: () -> T): T {
        if (callDeadline != null) ReserveDeadline.set(endOf(callDeadline))
        try {
            return block()
        } finally {
            ReserveDeadline.clear()
        }
    }
}
