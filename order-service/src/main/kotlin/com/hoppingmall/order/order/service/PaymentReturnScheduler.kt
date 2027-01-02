package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.PaymentReturnMetrics
import com.hoppingmall.order.order.domain.PaymentReturn
import com.hoppingmall.order.order.domain.repository.PaymentReturnRepository
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentCommandPort
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class PaymentReturnScheduler(
    private val paymentReturnRepository: PaymentReturnRepository,
    private val paymentCommandPort: PaymentCommandPort,
    private val paymentReturnMetrics: PaymentReturnMetrics,
    @Value("\${order.payment-return.batch-size:20}") private val batchSize: Int,
    @Value("\${order.payment-return.retry-base-ms:30000}") private val retryBaseMs: Long,
    @Value("\${order.payment-return.retry-max-ms:300000}") private val retryMaxMs: Long,
    @Value("\${order.payment-return.warn-after-attempts:5}") private val warnAfterAttempts: Int,
    @Value("\${order.payment-return.cleanup.retention-days:30}") private val retentionDays: Long,
    @Value("\${order.payment-return.cleanup.batch-size:1000}") private val cleanupBatchSize: Int
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${order.payment-return.scan-interval-ms:10000}")
    fun run() {
        try {
            deliverDue()
        } finally {
            refreshMetrics()
        }
    }

    fun deliverDue() {
        for (paymentReturn in paymentReturnRepository.findDue(LocalDateTime.now(), batchSize)) {
            if (claim(paymentReturn)) deliver(paymentReturn)
        }
    }

    @Scheduled(cron = "\${order.payment-return.cleanup.cron:0 50 3 * * ?}")
    fun cleanUp() {
        val cutoff = LocalDateTime.now().minusDays(retentionDays)
        var total = 0
        do {
            val ids = paymentReturnRepository.findFinishedIds(cutoff, cleanupBatchSize)
            if (ids.isNotEmpty()) paymentReturnRepository.deleteAllByIdInBatch(ids)
            total += ids.size
        } while (ids.size == cleanupBatchSize)
        if (total > 0) log.info("끝난 결제 반환 행 정리: deleted={}, retentionDays={}", total, retentionDays)
    }

    private fun claim(paymentReturn: PaymentReturn): Boolean {
        val delayMs = minOf(retryBaseMs shl minOf(paymentReturn.attempts, MAX_SHIFT), retryMaxMs)
        val nextAttemptAt = LocalDateTime.now().plus(Duration.ofMillis(delayMs))
        return paymentReturnRepository.claim(paymentReturn.id!!, paymentReturn.attempts, nextAttemptAt) == 1
    }

    private fun deliver(paymentReturn: PaymentReturn) {
        val orderId = paymentReturn.orderId
        when (paymentCommandPort.cancelPayment(orderId)) {
            PaymentCancellationResult.CANCELLED -> {
                paymentReturnRepository.complete(orderId, LocalDateTime.now())
                log.info("취소된 주문의 결제가 취소된 것을 확인함: orderId={}", orderId)
            }
            PaymentCancellationResult.NOT_FOUND -> {
                paymentReturnRepository.complete(orderId, LocalDateTime.now())
                log.warn("취소된 주문에 돌려줄 결제가 없어 끝냄: orderId={}", orderId)
            }
            PaymentCancellationResult.FAILED -> logFailure(paymentReturn)
        }
    }

    private fun logFailure(paymentReturn: PaymentReturn) {
        val attempts = paymentReturn.attempts + 1
        if (attempts >= warnAfterAttempts) {
            log.warn("취소된 주문의 결제 취소가 계속 실패함: orderId={}, attempts={}, createdAt={}", paymentReturn.orderId, attempts, paymentReturn.createdAt)
        } else {
            log.info("취소된 주문의 결제 취소 실패, 다시 요청함: orderId={}, attempts={}", paymentReturn.orderId, attempts)
        }
    }

    private fun refreshMetrics() {
        val oldest = paymentReturnRepository.findFirstByStatusOrderByCreatedAtAsc(PaymentReturn.PENDING)?.createdAt
        paymentReturnMetrics.update(paymentReturnRepository.countByStatus(PaymentReturn.PENDING), oldest)
    }

    companion object {
        private const val MAX_SHIFT = 10
    }
}
