package com.hoppingmall.order.order.service

import com.hoppingmall.common.grpc.TransientGrpcFailurePredicate
import com.hoppingmall.order.metrics.StockRestorationMetrics
import com.hoppingmall.order.order.domain.StockRestoration
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class StockRestorationScheduler(
    private val stockRestorationRepository: StockRestorationRepository,
    private val stockRestorationDelivery: StockRestorationDelivery,
    private val stockRestorationMetrics: StockRestorationMetrics,
    @Value("\${order.stock-restoration.batch-size:100}") private val batchSize: Int,
    @Value("\${order.stock-restoration.retry-base-ms:10000}") private val retryBaseMs: Long,
    @Value("\${order.stock-restoration.retry-max-ms:60000}") private val retryMaxMs: Long,
    @Value("\${order.stock-restoration.warn-after-attempts:5}") private val warnAfterAttempts: Int,
    @Value("\${order.stock-restoration.cleanup.retention-days:30}") private val retentionDays: Long,
    @Value("\${order.stock-restoration.cleanup.batch-size:1000}") private val cleanupBatchSize: Int
) {

    private val log = LoggerFactory.getLogger(javaClass)

    private val noAnswer = TransientGrpcFailurePredicate()

    @Scheduled(fixedDelayString = "\${order.stock-restoration.scan-interval-ms:10000}")
    fun run() {
        try {
            deliverDue()
        } finally {
            refreshMetrics()
        }
    }

    fun deliverDue() {
        for (restoration in stockRestorationRepository.findDue(LocalDateTime.now(), batchSize)) {
            if (!claim(restoration)) continue
            try {
                stockRestorationDelivery.deliver(restoration.orderId)
            } catch (e: Exception) {
                logFailure(restoration, e)
                if (isProductUnreachable(e)) return
            }
        }
    }

    @Scheduled(cron = "\${order.stock-restoration.cleanup.cron:0 40 3 * * ?}")
    fun cleanUp() {
        val cutoff = LocalDateTime.now().minusDays(retentionDays)
        var total = 0
        do {
            val ids = stockRestorationRepository.findFinishedIds(cutoff, cleanupBatchSize)
            if (ids.isNotEmpty()) stockRestorationRepository.deleteAllByIdInBatch(ids)
            total += ids.size
        } while (ids.size == cleanupBatchSize)
        if (total > 0) log.info("끝난 재고 복원 행 정리: deleted={}, retentionDays={}", total, retentionDays)
    }

    private fun claim(restoration: StockRestoration): Boolean {
        val delayMs = minOf(retryBaseMs shl minOf(restoration.attempts, MAX_SHIFT), retryMaxMs)
        val nextAttemptAt = LocalDateTime.now().plus(Duration.ofMillis(delayMs))
        return stockRestorationRepository.claim(restoration.id!!, restoration.attempts, nextAttemptAt) == 1
    }

    private fun logFailure(restoration: StockRestoration, cause: Exception) {
        val attempts = restoration.attempts + 1
        if (attempts >= warnAfterAttempts) {
            log.warn("취소된 주문의 재고 복원이 계속 실패함: orderId={}, attempts={}, createdAt={}", restoration.orderId, attempts, restoration.createdAt, cause)
        } else {
            log.info("취소된 주문의 재고 복원 실패, 다시 보냄: orderId={}, attempts={}, cause={}", restoration.orderId, attempts, cause.toString())
        }
    }

    private fun isProductUnreachable(cause: Exception): Boolean =
        noAnswer.test(cause) || cause is CallNotPermittedException

    private fun refreshMetrics() {
        val oldest = stockRestorationRepository.findFirstByStatusInOrderByCreatedAtAsc(StockRestoration.UNFINISHED)?.createdAt
        stockRestorationMetrics.update(stockRestorationRepository.countByStatusIn(StockRestoration.UNFINISHED), oldest)
    }

    companion object {
        private const val MAX_SHIFT = 10
    }
}
