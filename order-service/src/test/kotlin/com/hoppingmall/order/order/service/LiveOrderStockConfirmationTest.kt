package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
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
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.Optional

@DisplayName("취소되지 않은 주문의 밀린 재고 확정")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class LiveOrderStockConfirmationTest {

    private val sagaEventLogRepository: SagaEventLogRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val meterRegistry = SimpleMeterRegistry()
    private val transactionManager = mock<PlatformTransactionManager> { on { getTransaction(any()) } doReturn SimpleTransactionStatus() }
    private val confirmation = LiveOrderStockConfirmation(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
        TransactionTemplate(transactionManager), StockConfirmationMetrics(meterRegistry), 300_000
    )
    private val sagas = mutableListOf<SagaEventLog>()

    @BeforeEach
    fun setUp() {
        whenever(sagaEventLogRepository.findOverdueConfirmationsOfLiveOrders(any())).thenReturn(sagas)
    }

    @Test
    fun 확정하면_결제_완료_처리를_끝낸다() {
        val saga = given(1L, OrderStatus.SHIPPED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(true)

        confirmation.confirmOverdue()

        assertThat(saga.isFullyCompleted()).isTrue()
        assertThat(saga.isTimedOut()).isFalse()
        assertThat(refused()).isZero()
    }

    @Test
    fun 예약_id가_없는_주문은_product에_묻지_않고_끝낸다() {
        val saga = given(1L, OrderStatus.DELIVERED, reservationId = null)

        confirmation.confirmOverdue()

        assertThat(saga.isFullyCompleted()).isTrue()
        verify(inventoryCommandPort, never()).confirmReservations(any())
    }

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["SHIPPED", "DELIVERED", "CANCEL_FAILED"])
    fun 이미_풀린_예약이라_거절되면_다시_보내지_않게_닫고_수를_센다(status: OrderStatus) {
        val saga = given(1L, status)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(false)

        confirmation.confirmOverdue()

        assertThat(saga.isTimedOut()).isTrue()
        assertThat(saga.isFullyCompleted()).isFalse()
        assertThat(refused()).isEqualTo(1.0)
    }

    @Test
    fun 확정을_묻는_사이_취소가_다시_요청되면_거절돼도_닫지_않는다() {
        val saga = given(1L, OrderStatus.CANCEL_REQUESTED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(false)

        confirmation.confirmOverdue()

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

        confirmation.confirmOverdue()

        assertThat(saga.isTimedOut()).isFalse()
        verify(sagaEventLogRepository, never()).save(any<SagaEventLog>())
    }

    @Test
    fun 확정한_결과는_주문을_잠근_뒤_다시_읽은_상태에_남긴다() {
        given(1L, OrderStatus.SHIPPED)
        whenever(inventoryCommandPort.confirmReservations(listOf("rsv-1"))).thenReturn(true)

        confirmation.confirmOverdue()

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

        confirmation.confirmOverdue()

        assertThat(failed.isStockConfirmationOpen()).isTrue()
        assertThat(next.isFullyCompleted()).isTrue()
    }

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
        val saga = SagaEventLog(eventId = "payment-completed-$orderId", eventType = "PAYMENT_COMPLETED", orderId = orderId).apply {
            id = orderId
            markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        }
        whenever(sagaEventLogRepository.findById(orderId)).thenReturn(Optional.of(saga))
        sagas.add(saga)
        return saga
    }

    private fun pathTo(status: OrderStatus): List<OrderStatus> = listOf(OrderStatus.PAYING, OrderStatus.PAID) + when (status) {
        OrderStatus.DELIVERED -> listOf(OrderStatus.SHIPPED, OrderStatus.DELIVERED)
        OrderStatus.CANCEL_FAILED -> listOf(OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED)
        else -> listOf(status)
    }

    private fun refused(): Double = meterRegistry.counter("order.stock.confirmation.refused.live").count()
}
