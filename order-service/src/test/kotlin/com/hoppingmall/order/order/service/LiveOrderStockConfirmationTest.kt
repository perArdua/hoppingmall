package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.check
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("결제된 주문의 재고 확정 다시 보내기")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class LiveOrderStockConfirmationTest {

    private val sagaEventLogRepository: SagaEventLogRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val orderSagaConsumer: OrderSagaConsumer = mock()
    private val meterRegistry = SimpleMeterRegistry()
    private val transactionManager = mock<PlatformTransactionManager> { on { getTransaction(any()) } doReturn SimpleTransactionStatus() }
    private val confirmation = LiveOrderStockConfirmation(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
        TransactionTemplate(transactionManager), StockConfirmationMetrics(meterRegistry), orderSagaConsumer
    )
    private val sagas = mutableListOf<SagaEventLog>()

    @BeforeEach
    fun setUp() {
        whenever(sagaEventLogRepository.findDueConfirmations(any(), any(), any())).thenReturn(sagas).thenReturn(emptyList())
        whenever(sagaEventLogRepository.claimConfirmation(any(), any(), any())).thenReturn(1)
    }

    @Test
    fun 확정하면_결제_완료_처리를_끝낸다() {
        val saga = given(1L, OrderStatus.SHIPPED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(true)

        confirmation.confirmDue()

        assertThat(saga.isFullyCompleted()).isTrue()
        assertThat(saga.isTimedOut()).isFalse()
        assertThat(refused()).isZero()
    }

    @Test
    fun 예약_id가_없는_주문은_product에_묻지_않고_끝낸다() {
        val saga = given(1L, OrderStatus.DELIVERED, reservationId = null)

        confirmation.confirmDue()

        assertThat(saga.isFullyCompleted()).isTrue()
        verify(inventoryCommandPort, never()).confirmReservations(any())
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["SHIPPED", "DELIVERED", "CANCEL_FAILED"])
    fun 이미_풀린_예약이라_거절되면_다시_보내지_않게_닫고_수를_센다(status: OrderStatus) {
        val saga = given(1L, status)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(false)

        confirmation.confirmDue()

        assertThat(saga.isTimedOut()).isTrue()
        assertThat(saga.isFullyCompleted()).isFalse()
        assertThat(refused()).isEqualTo(1.0)
    }

    @Test
    fun 확정을_묻는_사이_취소가_다시_요청되면_거절돼도_닫지_않는다() {
        val saga = given(1L, OrderStatus.CANCEL_REQUESTED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(false)

        confirmation.confirmDue()

        assertThat(saga.isStockConfirmationOpen()).isTrue()
        assertThat(refused()).isZero()
    }

    @Test
    fun 확정을_묻는_사이_다른_처리가_끝냈으면_그대로_둔다() {
        val saga = given(1L, OrderStatus.SHIPPED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenAnswer {
            saga.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            false
        }

        confirmation.confirmDue()

        assertThat(saga.isTimedOut()).isFalse()
        verify(sagaEventLogRepository, never()).save(any<SagaEventLog>())
    }

    @Test
    fun 확정한_결과는_주문을_잠근_뒤_다시_읽은_상태에_남긴다() {
        given(1L, OrderStatus.SHIPPED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(true)

        confirmation.confirmDue()

        inOrder(inventoryCommandPort, orderRepository, sagaEventLogRepository) {
            verify(inventoryCommandPort).confirmReservations(listOf("rsv-1"))
            verify(orderRepository).lockById(1L)
            verify(sagaEventLogRepository).findById(1L)
        }
    }

    @Test
    fun 한_주문의_확정이_실패해도_열어_두고_다음_주문을_확정한다() {
        val failed = given(1L, OrderStatus.CANCEL_FAILED)
        val next = given(2L, OrderStatus.SHIPPED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenThrow(IllegalStateException("닿지 않음"))
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-2"))).thenReturn(true)

        confirmation.confirmDue()

        assertThat(failed.isStockConfirmationOpen()).isTrue()
        assertThat(next.isFullyCompleted()).isTrue()
    }

    @Test
    fun 결제_완료_주문의_확정이_거절되면_결제_완료_처리와_같은_이벤트로_취소를_맡긴다() {
        val saga = given(1L, OrderStatus.PAID)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(false)

        confirmation.confirmDue()

        verify(orderSagaConsumer).compensateFailedConfirmation(
            "payment-completed-1",
            PaymentCompletedEvent(paymentId = 100L, orderId = 1L, userId = 10L, amount = BigDecimal("1000"), transactionId = "1")
        )
        assertThat(saga.isStockConfirmationOpen()).isTrue()
        assertThat(refused()).isZero()
    }

    @Test
    fun 다른_인스턴스가_맡은_행은_보내지_않는다() {
        given(1L, OrderStatus.PAID)
        whenever(sagaEventLogRepository.claimConfirmation(any(), any(), any())).thenReturn(0)

        confirmation.confirmDue()

        verify(inventoryCommandPort, never()).confirmReservations(any())
    }

    @Test
    fun 세_번_연달아_실패하면_주기를_멈추고_남은_행은_맡지_않아_차례를_지킨다() {
        (1L..4L).forEach { given(it, OrderStatus.PAID) }
        whenever(inventoryCommandPort.confirmReservations(any())).thenThrow(IllegalStateException("닿지 않음"))

        confirmation.confirmDue()

        verify(inventoryCommandPort, times(3)).confirmReservations(any())
        verify(sagaEventLogRepository, never()).claimConfirmation(eq(4L), any(), any())
    }

    @Test
    fun 성공이_끼면_실패를_처음부터_다시_센다() {
        (1L..6L).forEach { given(it, OrderStatus.PAID) }
        whenever(inventoryCommandPort.confirmReservations(any())).thenThrow(IllegalStateException("닿지 않음"))
        doReturn(true).whenever(inventoryCommandPort).confirmReservations(listOf("rsv-3"))

        confirmation.confirmDue()

        verify(inventoryCommandPort).confirmReservations(listOf("rsv-6"))
    }

    @ParameterizedTest
    @CsvSource("0, 20", "1, 40", "2, 60", "3, 60", "1000, 60")
    fun 다음에_보낼_시각은_두_배씩_늘고_1분을_넘지_않는다(attempts: Int, seconds: Long) {
        val saga = given(1L, OrderStatus.PAID)
        ReflectionTestUtils.setField(saga, "confirmAttempts", attempts)
        val before = LocalDateTime.now()

        confirmation.confirmDue()

        verify(sagaEventLogRepository).claimConfirmation(
            eq(1L), eq(attempts), check { assertThat(it).isBetween(before.plusSeconds(seconds), LocalDateTime.now().plusSeconds(seconds)) }
        )
    }

    @Test
    fun 결제하고_10초가_지난_행부터_찾는다() {
        val before = LocalDateTime.now()

        confirmation.confirmDue()

        verify(sagaEventLogRepository).findDueConfirmations(
            check { assertThat(it).isBetween(before, LocalDateTime.now()) },
            check { assertThat(it).isBetween(before.minusSeconds(10), LocalDateTime.now().minusSeconds(10)) },
            eq(100)
        )
    }

    @Test
    fun 한_번에_읽을_만큼_가득_차면_남은_행을_이어서_보낸다() {
        given(1L, OrderStatus.PAID)
        given(2L, OrderStatus.PAID)
        whenever(sagaEventLogRepository.findDueConfirmations(any(), any(), any())).thenReturn(listOf(sagas[0])).thenReturn(listOf(sagas[1])).thenReturn(emptyList())
        whenever(inventoryCommandPort.confirmReservations(any())).thenReturn(true)

        confirmationOf(batchSize = 1, cycleBudgetMs = 30_000).confirmDue()

        assertThat(sagas).allMatch { it.isFullyCompleted() }
    }

    @Test
    fun 정한_시간을_다_쓰면_남은_행을_맡지_않고_다음_주기로_넘긴다() {
        given(1L, OrderStatus.PAID)
        given(2L, OrderStatus.PAID)
        whenever(inventoryCommandPort.confirmReservations(any())).thenAnswer {
            Thread.sleep(300)
            true
        }

        confirmationOf(batchSize = 2, cycleBudgetMs = 250).confirmDue()

        verify(sagaEventLogRepository, never()).claimConfirmation(eq(2L), any(), any())
    }

    private fun confirmationOf(batchSize: Int, cycleBudgetMs: Long) = LiveOrderStockConfirmation(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort, TransactionTemplate(transactionManager),
        StockConfirmationMetrics(meterRegistry), orderSagaConsumer, batchSize = batchSize, cycleBudgetMs = cycleBudgetMs
    )

    private fun given(orderId: Long, status: OrderStatus, reservationId: String? = "rsv-$orderId"): SagaEventLog {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("1000"))
        pathTo(status).forEach { order.updateStatus(it) }
        whenever(orderRepository.findById(orderId)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.findByOrderId(orderId)).thenReturn(
            listOf(
                OrderItem.create(
                    orderId = orderId, sellerId = 2L, productId = 3L, productName = "상품", productPrice = BigDecimal("1000"),
                    quantity = 1, reservationId = reservationId
                )
            )
        )
        val saga = SagaEventLog(eventId = "payment-completed-$orderId", eventType = "PAYMENT_COMPLETED", orderId = orderId, paymentId = 100L, paymentAmount = BigDecimal("1000")).apply {
            id = orderId
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        }
        whenever(sagaEventLogRepository.findById(orderId)).thenReturn(Optional.of(saga))
        sagas.add(saga)
        return saga
    }

    private fun pathTo(status: OrderStatus): List<OrderStatus> = listOf(OrderStatus.PAYING, OrderStatus.PAID) + when (status) {
        OrderStatus.PAID -> emptyList()
        OrderStatus.DELIVERED -> listOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED)
        OrderStatus.CANCEL_FAILED -> listOf(OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED)
        else -> listOf(status)
    }

    private fun refused(): Double = meterRegistry.counter("order.stock.confirmation.refused.live").count()
}
