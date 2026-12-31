package com.hoppingmall.payment.refund.service

import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.KafkaPaymentEventPublisher
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentCommandServiceImpl
import com.hoppingmall.payment.payment.service.PaymentEventService
import com.hoppingmall.payment.payment.service.PaymentNotificationService
import com.hoppingmall.payment.point.domain.Point
import com.hoppingmall.payment.point.domain.PointHistory
import com.hoppingmall.payment.point.domain.PointHistoryRepository
import com.hoppingmall.payment.point.domain.PointRepository
import com.hoppingmall.payment.point.enum.PointType
import com.hoppingmall.payment.point.service.PointCommandServiceImpl
import com.hoppingmall.payment.point.service.PointDomainService
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.OrderSummary
import com.hoppingmall.payment.port.OrderSummaryQueryPort
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import com.hoppingmall.payment.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.payment.refund.dto.event.RefundItemEvent
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.aop.framework.ProxyFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("결제 취소가 끝나기 전에 받아들인 환불의 완료 이벤트 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundDuringPaymentCancelMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var refundEventLogRepository: RefundEventLogRepository

    @Autowired
    private lateinit var pointRepository: PointRepository

    @Autowired
    private lateinit var pointHistoryRepository: PointHistoryRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val published = CopyOnWriteArrayList<String>()

    private val recorder = object : TransactionalEventPublisher {
        override fun publishEvent(
            aggregateType: String,
            aggregateId: String,
            eventType: String,
            eventData: Any,
            topic: String,
            partitionKey: String?
        ) {
            published.add(eventType)
        }
    }

    private val orderAsked = CountDownLatch(1)
    private val orderAnswers = CountDownLatch(1)

    private val awaitingOrder = object : OrderSummaryQueryPort {
        override fun findOrder(orderId: Long): OrderSummary {
            orderAsked.countDown()
            orderAnswers.await(20, TimeUnit.SECONDS)
            return OrderSummary(orderId = orderId, buyerId = USER_ID, totalAmount = BigDecimal("50000"), status = "PAYING")
        }
    }

    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val orderCommandPort: OrderCommandPort = mock()
    private val productStatisticsPort: ProductStatisticsPort = mock()
    private val refundNotificationService: PaymentNotificationService = mock()

    private lateinit var paymentCommandService: PaymentCommandService
    private lateinit var consumer: RefundCompletionConsumer

    @BeforeEach
    fun setUp() {
        listOf("refund_event_log_steps", "refund_event_logs", "point_histories", "points", "payments")
            .forEach { jdbcTemplate.update("DELETE FROM $it") }
        val paymentEventService = PaymentEventService(KafkaPaymentEventPublisher(recorder))
        val pointCommandService = PointCommandServiceImpl(
            pointRepository, pointHistoryRepository, PointDomainService(pointRepository, transactionManager)
        )
        paymentCommandService = transactional<PaymentCommandService>(
            PaymentCommandServiceImpl(
                paymentRepository, mock(), paymentEventService, mock(), mock(), mock(), mock(),
                awaitingOrder, transactionManager, pointCommandService
            )
        )
        consumer = RefundCompletionConsumer(
            refundEventLogRepository,
            transactional(
                RefundLocalOperationService(
                    paymentRepository, pointCommandService, mock(), refundEventLogRepository,
                    mock(), paymentEventService, refundNotificationService
                )
            ),
            inventoryCommandPort,
            orderCommandPort,
            productStatisticsPort,
            mock()
        )
    }

    @AfterEach
    fun releaseOrderAnswer() = orderAnswers.countDown()

    @Test
    fun 취소_중에_받아들인_부분_환불은_재고를_돌리지_않고_다시_와도_그대로다() {
        val payment = savedPayment(usedPoints = 0)
        val event = refundEvent(payment, isFullRefund = false, pointRefundAmount = 0)

        consumeWhileCancelling(payment, event)

        assertOnlyCancelReturnsStock(payment, event)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 3000])
    fun 취소_중에_받아들인_전체_환불은_취소된_결제를_덮어쓰지_않고_재고를_돌리지_않는다(usedPoints: Int) {
        val payment = savedPayment(usedPoints)
        val event = refundEvent(payment, isFullRefund = true, pointRefundAmount = usedPoints)

        consumeWhileCancelling(payment, event)

        assertOnlyCancelReturnsStock(payment, event)
        assertThat(balance()).isEqualByComparingTo("10000")
    }

    @Test
    fun 로컬_단계만_끝내고_멈춘_환불도_결제가_취소돼_있으면_재고를_돌리지_않는다() {
        val payment = savedPayment(usedPoints = 0)
        jdbcTemplate.update("UPDATE payments SET status = 'CANCELLED' WHERE id = ?", payment.id)
        refundEventLogRepository.save(
            RefundEventLog(EVENT_ID, "REFUND_COMPLETED", REFUND_ID, ORDER_ID).apply {
                listOf(RefundEventLog.PAYMENT_UPDATED, RefundEventLog.COUPON_RESTORED, RefundEventLog.POINTS_REFUNDED)
                    .forEach(::markStepCompleted)
            }
        )

        consumer.processRefundCompletion(refundEvent(payment, isFullRefund = false, pointRefundAmount = 0))

        verifyNoInteractions(inventoryCommandPort, orderCommandPort)
        assertThat(refundLog().isAllStepsCompleted()).isTrue()
    }

    @Test
    fun 성공한_결제의_전체_환불은_다시_와도_재고를_한_번_돌리고_주문을_한_번_닫는다() {
        val payment = savedPayment(usedPoints = 0)
        val event = refundEvent(payment, isFullRefund = true, pointRefundAmount = 0)

        repeat(2) { consumer.processRefundCompletion(event) }

        verify(inventoryCommandPort, times(1)).increaseStock(PRODUCT_ID, 3, "refund-$REFUND_ID-item-11")
        verify(orderCommandPort, times(1)).cancelOrder(ORDER_ID)
        assertThat(statusOf(payment)).isEqualTo("REFUNDED")
        assertThat(refundLog().isAllStepsCompleted()).isTrue()
    }

    private fun consumeWhileCancelling(payment: Payment, event: RefundCompletedEvent) {
        val cancelling = executor.submit { paymentCommandService.cancelPayment(payment.id!!, USER_ID) }
        assertThat(orderAsked.await(20, TimeUnit.SECONDS)).isTrue()
        assertThat(statusOf(payment)).isEqualTo("SUCCESS")

        val enteredAt = AtomicLong()
        val refunding = executor.submit {
            enteredAt.set(System.currentTimeMillis())
            consumer.processRefundCompletion(event)
        }
        awaitLockWait(refunding, enteredAt, "환불 완료 이벤트 처리", "payments")
        orderAnswers.countDown()
        cancelling.get(30, TimeUnit.SECONDS)
        refunding.get(30, TimeUnit.SECONDS)
    }

    private fun assertOnlyCancelReturnsStock(payment: Payment, event: RefundCompletedEvent) {
        assertThat(statusOf(payment)).isEqualTo("CANCELLED")
        assertThat(refundLog().isAllStepsCompleted()).isTrue()

        consumer.processRefundCompletion(event)

        assertThat(statusOf(payment)).isEqualTo("CANCELLED")
        verifyNoInteractions(inventoryCommandPort, orderCommandPort)
        verify(productStatisticsPort, times(1)).incrementRefundStats(any(), any(), any(), any<String>())
        verify(refundNotificationService, times(1))
            .publishRefundCompletedNotification(any(), any(), any(), any(), any(), anyOrNull())
        assertThat(published.count { it == "PaymentCancelled" }).isEqualTo(1)
        assertThat(published.count { it == "MembershipRevertRequested" }).isEqualTo(1)
    }

    private inline fun <reified T : Any> transactional(target: T): T =
        ProxyFactory(target).apply {
            addAdvice(TransactionInterceptor(transactionManager, AnnotationTransactionAttributeSource()))
        }.proxy as T

    private fun savedPayment(usedPoints: Int): Payment {
        val payment = Payment.create(
            orderId = ORDER_ID,
            userId = USER_ID,
            amount = BigDecimal(50000 - usedPoints),
            method = PaymentMethod.CREDIT_CARD,
            pointAmount = BigDecimal(usedPoints)
        )
        payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-1447", completedAt = LocalDateTime.now())
        val saved = paymentRepository.save(payment)
        pointRepository.save(Point(userId = USER_ID, balance = BigDecimal(10000 - usedPoints)))
        if (usedPoints > 0) {
            pointHistoryRepository.save(
                PointHistory(
                    userId = USER_ID,
                    amount = BigDecimal(-usedPoints),
                    type = PointType.USE,
                    reason = "결제 포인트 사용",
                    orderId = ORDER_ID,
                    paymentId = saved.id,
                    eventId = "use-${saved.id}"
                )
            )
        }
        return saved
    }

    private fun refundEvent(payment: Payment, isFullRefund: Boolean, pointRefundAmount: Int) = RefundCompletedEvent(
        eventId = EVENT_ID,
        refundId = REFUND_ID,
        orderId = ORDER_ID,
        paymentId = payment.id!!,
        buyerId = USER_ID,
        refundAmount = if (isFullRefund) payment.amount else BigDecimal("30000"),
        pointRefundAmount = BigDecimal(pointRefundAmount),
        isFullRefund = isFullRefund,
        couponId = null,
        items = listOf(RefundItemEvent(productId = PRODUCT_ID, quantity = 3, refundPrice = BigDecimal("30000"), orderItemId = 11L))
    )

    private fun refundLog(): RefundEventLog = refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)!!

    private fun statusOf(payment: Payment): String =
        jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String::class.java, payment.id)!!

    private fun balance(): BigDecimal =
        jdbcTemplate.queryForObject("SELECT balance FROM points WHERE user_id = ?", BigDecimal::class.java, USER_ID)!!

    companion object {
        private const val USER_ID = 1447L
        private const val ORDER_ID = 14470L
        private const val REFUND_ID = 1447L
        private const val PRODUCT_ID = 101L
        private const val EVENT_ID = "refund-completed-1447"
    }
}
