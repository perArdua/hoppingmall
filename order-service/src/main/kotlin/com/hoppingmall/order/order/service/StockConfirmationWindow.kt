package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class StockConfirmationWindow(
    private val sagaEventLogRepository: SagaEventLogRepository,
    @Value("\${order.stock-confirmation.first-delay-ms:10000}") private val firstDelayMs: Long,
    @Value("\${order.stock-confirmation.retry-max-ms:60000}") private val retryMaxMs: Long,
    @Value("\${order.stock-confirmation.scan-interval-ms:5000}") private val scanIntervalMs: Long
) {

    fun retryAfterSecondsIfOpen(orderId: Long): Long? {
        val open = sagaEventLogRepository.findOpenStockConfirmation(orderId) ?: return null
        val openedAt = open.createdAt ?: return null
        return retryAfterSeconds(openedAt, open.nextConfirmAt, LocalDateTime.now())
    }

    fun orderIdsAwaitingConfirmation(paidItems: Collection<OrderItem>): Set<Long> {
        val reservedOrderIds = paidItems.filter { it.reservationId != null }.map { it.orderId }.toSet()
        if (reservedOrderIds.isEmpty()) return emptySet()
        return sagaEventLogRepository.findOrderIdsWithOpenStockConfirmation(reservedOrderIds).toSet()
    }

    internal fun retryAfterSeconds(openedAt: LocalDateTime, nextConfirmAt: LocalDateTime?, now: LocalDateTime): Long {
        val elapsedMs = Duration.between(openedAt, now).toMillis()
        val resendAt = nextConfirmAt ?: openedAt.plus(Duration.ofMillis(firstDelayMs))
        val untilResentMs = Duration.between(now, resendAt).toMillis() + scanIntervalMs
        val waitMs = if (untilResentMs > 0) minOf(elapsedMs, untilResentMs) else elapsedMs
        return maxOf((minOf(waitMs, retryMaxMs) + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND, 1)
    }

    companion object {
        private const val MILLIS_PER_SECOND = 1000L
    }
}
