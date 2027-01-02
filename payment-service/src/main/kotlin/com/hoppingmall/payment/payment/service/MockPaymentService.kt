package com.hoppingmall.payment.payment.service

import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.dto.PaymentResult
import com.hoppingmall.payment.payment.exception.PaymentException
import com.hoppingmall.payment.payment.exception.PaymentInvalidAmountException
import com.hoppingmall.payment.payment.exception.code.PaymentErrorCode
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.UUID

@Service
class MockPaymentService : PaymentService {

    private val logger = LoggerFactory.getLogger(MockPaymentService::class.java)

    override fun processPayment(payment: Payment): PaymentResult {
        validatePayment(payment)

        return PaymentResult.success(
            payment = payment,
            transactionId = generateMockTransactionId()
        )
    }

    override fun findResult(payment: Payment): PaymentResult? = null

    override fun cancel(payment: Payment, transactionId: String) {
        logger.info("모의 결제 취소: paymentId={}, transactionId={}", payment.id, transactionId)
    }

    private fun validatePayment(payment: Payment) {
        if (payment.amount <= BigDecimal.ZERO) {
            throw PaymentInvalidAmountException()
        }
        if (payment.orderId <= 0) {
            throw PaymentException(PaymentErrorCode.PAYMENT_INVALID_ORDER)
        }
        if (payment.userId <= 0) {
            throw PaymentException(PaymentErrorCode.PAYMENT_ACCESS_DENIED)
        }
    }

    private fun generateMockTransactionId(): String =
        "MOCK_${UUID.randomUUID()}"
}
