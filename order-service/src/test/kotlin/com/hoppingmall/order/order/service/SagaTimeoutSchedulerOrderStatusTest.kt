package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.SagaCompensationMetrics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.support.advanceTo
import com.hoppingmall.order.support.pendingStockRestorations
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("saga 타임아웃 보상의 주문 상태별 선점")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class SagaTimeoutSchedulerOrderStatusTest {

    @Mock
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Mock
    private lateinit var orderRepository: OrderRepository

    @Mock
    private lateinit var orderItemRepository: OrderItemRepository

    @Mock
    private lateinit var inventoryCommandPort: InventoryCommandPort

    @Mock
    private lateinit var paymentQueryPort: PaymentQueryPort

    @Mock
    private lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @Mock
    private lateinit var transactionTemplate: TransactionTemplate

    @Mock
    private lateinit var sagaCompensationMetrics: SagaCompensationMetrics

    private lateinit var scheduler: SagaTimeoutScheduler

    private lateinit var saga: SagaEventLog

    private val paymentReturnRecorder = mock<PaymentReturnRecorder>()

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(transactionTemplate.execute(any<TransactionCallback<Any>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as TransactionCallback<Any?>
            callback.doInTransaction(mock())
        }
        val recorder = mock<StockRestorationRecorder>()
        Mockito.lenient().`when`(recorder.recordForSagaCancel(1L)).thenReturn(true)
        scheduler = SagaTimeoutScheduler(
            sagaEventLogRepository,
            orderRepository,
            paymentQueryPort,
            transactionalEventPublisher,
            transactionTemplate,
            sagaCompensationMetrics,
            recorder,
            StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort),
            paymentReturnRecorder
        )
        saga = SagaEventLog(
            eventId = "payment-completed-txn-745", eventType = "PAYMENT_COMPLETED", orderId = ORDER_ID, paymentId = 100L,
            createdAt = LocalDateTime.now().minusDays(1)
        )
            .apply {
                id = SAGA_ID
                markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
            }
        whenever(sagaEventLogRepository.findTimedOutSagas(any(), any())).thenReturn(listOf(saga))
        whenever(sagaEventLogRepository.findById(SAGA_ID)).thenReturn(Optional.of(saga))
        Mockito.lenient().`when`(sagaEventLogRepository.save(any<SagaEventLog>())).thenAnswer { it.arguments[0] }
    }

    @Test
    fun 이미_취소된_주문의_saga는_재고와_결제를_건드리지_않고_타임아웃으로만_표시한다() {
        givenOrder(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCELLED)

        scheduler.checkTimedOutSagas()

        assertThat(saga.isTimedOut()).isTrue()
        verify(inventoryCommandPort, never()).cancelReservations(any())
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), any(), any())
    }

    @Test
    fun 조회한_뒤_배송이_시작된_주문의_saga는_닫지_않고_재고_확정에_맡긴다() {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED)

        scheduler.checkTimedOutSagas()

        assertThat(saga.isStockConfirmationOpen()).isTrue()
        assertThat(saga.isTimeoutClaimed()).isFalse()
        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
        verify(inventoryCommandPort, never()).cancelReservations(any())
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), any(), any())
    }

    @Test
    fun 선점한_뒤_끝나지_않은_saga는_다음_주기에_주문을_취소하고_재고를_복원한다() {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID)
        givenReservation()
        saga.claimTimeout()

        scheduler.checkTimedOutSagas()

        verify(inventoryCommandPort).cancelReservations(listOf(RESERVATION_ID))
        verify(inventoryCommandPort).cancelConfirmedReservations(listOf(RESERVATION_ID))
        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        assertThat(saga.isTimedOut()).isTrue()
        verify(transactionalEventPublisher).publishEvent(any(), eq(ORDER_ID.toString()), eq("PaymentReversalRequested"), any(), any(), any())
    }

    @Test
    fun 시간_초과_보상이_결제_완료_주문을_취소하면_준비_중인_배송도_함께_취소한다() {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID)
        givenReservation()
        saga.claimTimeout()

        scheduler.checkTimedOutSagas()

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verify(orderRepository).cancelPreparingShipping(ORDER_ID)
    }

    @Test
    fun 결제를_조회하는_사이에_재고가_확정되면_주문을_취소하지_않는다() {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID)
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).thenAnswer {
            saga.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            null
        }

        scheduler.checkTimedOutSagas()

        assertThat(order.status).isEqualTo(OrderStatus.PAID)
        assertThat(saga.isTimedOut()).isFalse()
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), any(), any())
    }

    @Test
    fun 결제를_조회하는_사이에_사용자가_취소를_요청하면_saga를_닫지_않는다() {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID)
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).thenAnswer {
            order.updateStatus(OrderStatus.CANCEL_REQUESTED)
            null
        }

        scheduler.checkTimedOutSagas()

        assertThat(order.status).isEqualTo(OrderStatus.CANCEL_REQUESTED)
        assertThat(saga.isStockConfirmationOpen()).isTrue()
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), any(), any())
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["SHIPPED", "CANCEL_REQUESTED", "CANCELLED"])
    fun 결제를_조회하는_사이에_주문_상태가_바뀌면_결제_취소를_다시_요청할_행을_남기지_않는다(changed: OrderStatus) {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID)
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).thenAnswer {
            if (changed == OrderStatus.CANCELLED) order.updateStatus(OrderStatus.CANCEL_REQUESTED)
            order.advanceTo(changed)
            null
        }

        scheduler.checkTimedOutSagas()

        assertThat(order.status).isEqualTo(changed)
        verify(paymentReturnRecorder, never()).record(any())
    }

    @Test
    fun 선점한_사이에_사용자가_취소를_요청했으면_재고와_결제를_건드리지_않는다() {
        val order = givenOrder(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED)
        saga.claimTimeout()

        scheduler.checkTimedOutSagas()

        verify(inventoryCommandPort, never()).cancelReservations(any())
        verify(inventoryCommandPort, never()).cancelConfirmedReservations(any())
        assertThat(order.status).isEqualTo(OrderStatus.CANCEL_REQUESTED)
        assertThat(saga.isStockConfirmationOpen()).isTrue()
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), any(), any())
        verify(sagaCompensationMetrics, never()).recordTimeoutTriggered()
    }

    private fun givenOrder(vararg path: OrderStatus): Order {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        path.forEach { order.advanceTo(it) }
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        return order
    }

    private fun givenReservation() {
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(
            listOf(
                OrderItem.create(
                    orderId = ORDER_ID, sellerId = 2L, productId = 3L,
                    productName = "상품A", productPrice = BigDecimal("50000"),
                    quantity = 1, reservationId = RESERVATION_ID
                )
            )
        )
    }

    companion object {
        private const val ORDER_ID = 1L
        private const val SAGA_ID = 100L
        private const val RESERVATION_ID = "rsv-1"
    }
}
