package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
class StockConfirmationMetricsRefresher(
    private val sagaEventLogRepository: SagaEventLogRepository,
    private val stockConfirmationMetrics: StockConfirmationMetrics
) {

    @Scheduled(fixedDelayString = "\${order.stock-confirmation.metrics-interval-ms:10000}")
    fun refresh() {
        val pending = sagaEventLogRepository.findPendingStockConfirmation()
        stockConfirmationMetrics.update(pending.pendingCount, pending.oldestCreatedAt)
    }
}
