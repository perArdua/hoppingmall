package com.hoppingmall.payment.payment.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.grpc.GrpcPaymentCommandService
import com.hoppingmall.payment.payment.domain.CompensationEventLog
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.grpc.cancelPaymentByOrderRequest
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("시스템이 취소한 주문의 돈을 두 길로 돌려줄 때 payment가 보내는 알림")
@DisplayNameGeneration(ReplaceUnderscores::class)
class PaymentReturnNotificationTest {

    private val paymentRepository: PaymentRepository = mock()
    private val compensationEventLogService: CompensationEventLogService = mock()
    private val notifications = mutableListOf<String>()

    private val publisher = object : TransactionalEventPublisher {
        override fun publishEvent(
            aggregateType: String, aggregateId: String, eventType: String, eventData: Any, topic: String, partitionKey: String?
        ) {
            val data = eventData as Map<*, *>
            notifications.add("$partitionKey|${data["type"]}|${data["title"]}|${data["content"]}")
        }
    }

    private val paymentCommandService = PaymentCommandServiceImpl(
        paymentRepository, mock(), mock(), PaymentNotificationService(publisher, NotificationEventFactory(), ObjectMapper()),
        mock(), mock(), mock(), mock(), mock(), mock()
    )

    private val reversal = PaymentCompensationConsumer(compensationEventLogService, paymentCommandService, mock(), ObjectMapper())

    private val grpc = GrpcPaymentCommandService(paymentCommandService, mock())

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun 어느_길이_먼저_와도_한_건이고_돈_이야기만_한다(reversalFirst: Boolean) {
        givenPaidPayment()

        val ways = listOf(::returnByReversal, ::returnByOrder)
        (if (reversalFirst) ways else ways.reversed()).forEach { it() }

        assertThat(notifications).containsExactly(
            "1|PAYMENT_CANCELLED|결제가 취소되었습니다|주문번호 200의 결제가 취소되었습니다. 취소 금액: 50000원"
        )
    }

    private fun returnByReversal() = reversal.handlePaymentReversal(
        """{"eventType":"PaymentReversalRequested","eventId":"reversal-1","orderId":200,"paymentId":100,"userId":1,"reason":"INVENTORY_CONFIRM_FAILED"}"""
    )

    private fun returnByOrder() {
        runBlocking { grpc.cancelPaymentByOrder(cancelPaymentByOrderRequest { orderId = 200L }) }
    }

    private fun givenPaidPayment() {
        val payment = Payment.create(orderId = 200L, userId = 1L, amount = BigDecimal("50000"), method = PaymentMethod.CREDIT_CARD)
        ReflectionTestUtils.setField(payment, "id", 100L)
        payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "txn-1", completedAt = LocalDateTime.now())
        whenever(paymentRepository.findByIdForUpdate(100L)).thenReturn(payment)
        whenever(paymentRepository.findByActiveOrderId(200L)).thenReturn(payment)
        whenever(paymentRepository.save(any<Payment>())).thenAnswer { it.arguments[0] }
        whenever(compensationEventLogService.saveIfAbsent(any(), any(), any(), any())).thenReturn(
            CompensationEventLog(eventId = "reversal-1", compensationType = "PAYMENT_REVERSAL", paymentId = 100L, orderId = 200L)
        )
    }
}
