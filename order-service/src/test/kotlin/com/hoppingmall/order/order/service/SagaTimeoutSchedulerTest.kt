package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.check
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("SagaTimeoutScheduler")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class SagaTimeoutSchedulerTest {

    @Mock
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Mock
    private lateinit var orderRepository: OrderRepository

    @Mock
    private lateinit var paymentQueryPort: PaymentQueryPort

    @Mock
    private lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @Mock
    private lateinit var transactionTemplate: TransactionTemplate

    @Mock
    private lateinit var sagaCompensationMetrics: SagaCompensationMetrics

    private lateinit var scheduler: SagaTimeoutScheduler

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(transactionTemplate.execute(any<TransactionCallback<Any>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as TransactionCallback<Any?>
            callback.doInTransaction(mock())
        }
        scheduler = SagaTimeoutScheduler(
            sagaEventLogRepository,
            orderRepository,
            paymentQueryPort,
            transactionalEventPublisher,
            transactionTemplate,
            sagaCompensationMetrics,
            mock(),
            mock(),
            paymentReturnRecorder = mock()
        )
    }

    @Test
    fun 타임아웃된_saga를_감지하여_보상_트랜잭션을_트리거한다() {
        val saga = SagaEventLog(
            eventId = "payment-completed-txn-1",
            eventType = "PAYMENT_COMPLETED",
            orderId = 1L,
            paymentId = 100L,
            timeoutAt = LocalDateTime.now().minusMinutes(1)
        ).apply {
            id = 100L
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        }
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)

        whenever(sagaEventLogRepository.findTimedOutSagas(any())).thenReturn(listOf(saga))
        whenever(sagaEventLogRepository.findById(100L)).thenReturn(Optional.of(saga))
        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))
        whenever(sagaEventLogRepository.save(any<SagaEventLog>())).thenAnswer { it.arguments[0] }

        scheduler.checkTimedOutSagas()

        assertThat(saga.isTimedOut()).isTrue()
        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verify(transactionalEventPublisher).publishEvent(
            aggregateType = eq("Order"),
            aggregateId = eq("1"),
            eventType = eq("PaymentReversalRequested"),
            eventData = check<Any> {
                @Suppress("UNCHECKED_CAST")
                val data = it as Map<String, Any?>
                assertThat(data["paymentId"]).isEqualTo(100L)
                assertThat(data["userId"]).isEqualTo(10L)
                assertThat(data["reason"]).isEqualTo("SAGA_TIMEOUT")
            },
            topic = eq("payment-reversal"),
            partitionKey = eq("1")
        )
    }

    @Test
    fun paymentId가_없는_타임아웃_saga는_결제를_조회해_결제_ID와_결제액을_채워_역보상을_발행한다() {
        val saga = SagaEventLog(
            eventId = "payment-completed-txn-4",
            eventType = "PAYMENT_COMPLETED",
            orderId = 4L,
            timeoutAt = LocalDateTime.now().minusMinutes(1)
        ).apply {
            id = 400L
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        }
        val order = Order.create(buyerId = 40L, totalAmount = BigDecimal("10000"))
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)

        whenever(sagaEventLogRepository.findTimedOutSagas(any())).thenReturn(listOf(saga))
        whenever(sagaEventLogRepository.findById(400L)).thenReturn(Optional.of(saga))
        whenever(orderRepository.findById(4L)).thenReturn(Optional.of(order))
        whenever(sagaEventLogRepository.save(any<SagaEventLog>())).thenAnswer { it.arguments[0] }
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(4L)).thenReturn(
            PaymentInfo(id = 400L, orderId = 4L, amount = BigDecimal("10000.00"), pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS")
        )

        scheduler.checkTimedOutSagas()

        verify(transactionalEventPublisher).publishEvent(
            aggregateType = eq("Order"),
            aggregateId = eq("4"),
            eventType = eq("PaymentReversalRequested"),
            eventData = check<Any> {
                @Suppress("UNCHECKED_CAST")
                val data = it as Map<String, Any?>
                assertThat(data["paymentId"]).isEqualTo(400L)
                assertThat(data["amount"]).isEqualTo("10000.00")
                assertThat(data["userId"]).isEqualTo(40L)
                assertThat(data["reason"]).isEqualTo("SAGA_TIMEOUT")
            },
            topic = eq("payment-reversal"),
            partitionKey = eq("4")
        )
    }

    @Test
    fun 타임아웃된_saga가_없으면_아무것도_하지_않는다() {
        whenever(sagaEventLogRepository.findTimedOutSagas(any())).thenReturn(emptyList())

        scheduler.checkTimedOutSagas()

        verify(sagaEventLogRepository, never()).findById(any())
        verify(transactionalEventPublisher, never()).publishEvent(
            any(), any(), any(), any(), any(), any()
        )
    }

    @Test
    fun 이미_타임아웃_처리된_saga는_중복_보상하지_않는다() {
        val saga = SagaEventLog(
            eventId = "payment-completed-txn-2",
            eventType = "PAYMENT_COMPLETED",
            orderId = 2L,
            timeoutAt = LocalDateTime.now().minusMinutes(1)
        ).apply {
            id = 200L
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            markAsTimedOut()
        }

        whenever(sagaEventLogRepository.findTimedOutSagas(any())).thenReturn(listOf(saga))
        whenever(sagaEventLogRepository.findById(200L)).thenReturn(Optional.of(saga))

        scheduler.checkTimedOutSagas()

        verify(transactionalEventPublisher, never()).publishEvent(
            any(), any(), any(), any(), any(), any()
        )
    }

    @Test
    fun 시간_초과_검사를_정한_간격으로_되풀이하도록_등록한다() {
        val scheduled = SagaTimeoutScheduler::class.java.getMethod("checkTimedOutSagas").getAnnotation(Scheduled::class.java)

        assertThat(scheduled.fixedDelayString).isEqualTo("\${saga.timeout-scan-interval-ms:60000}")
    }

    @Test
    fun 이미_완료된_saga는_보상하지_않는다() {
        val saga = SagaEventLog(
            eventId = "payment-completed-txn-3",
            eventType = "PAYMENT_COMPLETED",
            orderId = 3L,
            timeoutAt = LocalDateTime.now().minusMinutes(1)
        ).apply {
            id = 300L
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
        }

        whenever(sagaEventLogRepository.findTimedOutSagas(any())).thenReturn(listOf(saga))
        whenever(sagaEventLogRepository.findById(300L)).thenReturn(Optional.of(saga))

        scheduler.checkTimedOutSagas()

        verify(transactionalEventPublisher, never()).publishEvent(
            any(), any(), any(), any(), any(), any()
        )
    }
}
