package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.repository.PaymentReturnRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.LocalDateTime

@Component
class PaymentReturnRecorder(
    private val paymentReturnRepository: PaymentReturnRepository,
    @Value("\${order.payment-return.first-retry-delay-ms:60000}") private val firstRetryDelayMs: Long
) {

    @Transactional(propagation = Propagation.MANDATORY)
    fun record(orderId: Long) {
        val now = LocalDateTime.now()
        paymentReturnRepository.insertIfAbsent(orderId, now, now.plus(Duration.ofMillis(firstRetryDelayMs)))
    }
}
