package com.hoppingmall.payment.payment.service

import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentStatus
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.LocalDateTime

@Component
class StalePendingPaymentScheduler(
    private val paymentRepository: PaymentRepository,
    private val paymentCommandService: PaymentCommandService,
    @Value("\${payment.stale-pending.age-ms:300000}") private val staleAgeMs: Long
) {

    private val logger = LoggerFactory.getLogger(StalePendingPaymentScheduler::class.java)

    init {
        require(staleAgeMs > LONGEST_PAYMENT_REQUEST_MS) {
            "payment.stale-pending.age-ms는 결제 요청이 결과를 저장하기까지 걸릴 수 있는 시간(${LONGEST_PAYMENT_REQUEST_MS}ms)보다 길어야 한다: $staleAgeMs"
        }
    }

    @Scheduled(fixedDelayString = "\${payment.stale-pending.scan-interval-ms:60000}")
    fun closeStalePendingPayments() {
        val createdBefore = LocalDateTime.now().minus(Duration.ofMillis(staleAgeMs))
        var afterId = 0L
        while (true) {
            val ids = paymentRepository.findIdsByStatusCreatedBefore(
                PaymentStatus.PENDING, createdBefore, afterId, PageRequest.of(0, BATCH_SIZE)
            )
            if (ids.isEmpty()) return
            ids.forEach { close(it) }
            afterId = ids.last()
        }
    }

    private fun close(paymentId: Long) {
        try {
            paymentCommandService.closePendingPayment(paymentId)
        } catch (e: Exception) {
            logger.error("오래된 진행 중 결제를 닫지 못해 다음 주기에 다시 시도: paymentId={}", paymentId, e)
        }
    }

    companion object {
        const val LONGEST_PAYMENT_REQUEST_MS = 60_000L
        private const val BATCH_SIZE = 100
    }
}
