package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.order.support.pendingStockRestorations
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal

@DisplayName("결제 취소 완료 처리의 재고 호출 재시도 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderCancellationResultRetryMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val inventoryCommandPort: InventoryCommandPort = mock()

    private val transactionalEventPublisher: TransactionalEventPublisher = mock()

    private val objectMapper = ObjectMapper()

    private lateinit var consumer: OrderCancellationResultConsumer

    private val stockRestorationRecorder: StockRestorationRecorder = mock()

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM saga_event_log_steps")
        jdbcTemplate.update("DELETE FROM saga_event_logs")
        consumer = OrderCancellationResultConsumer(
            orderRepository,
            sagaEventLogRepository,
            stockRestorationRecorder, StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort),
            transactionalEventPublisher,
            objectMapper,
            TransactionTemplate(transactionManager),
            mock(),
            paymentReturnRecorder = mock()
        )
    }

    @Test
    fun 확정된_예약_취소_호출이_실패해도_메시지는_끝나고_다시_와도_다시_부르지_않는다() {
        val orderId = saveCancelRequestedOrder()
        doThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .doNothing()
            .whenever(inventoryCommandPort).cancelConfirmedReservations(any())

        assertThatCode { consumer.handleCancellationResult(completedMessage(orderId)) }
            .doesNotThrowAnyException()
        assertThatCode { consumer.handleCancellationResult(completedMessage(orderId)) }
            .doesNotThrowAnyException()

        verify(stockRestorationRecorder, times(1)).record(orderId)
        verify(inventoryCommandPort, times(1)).cancelConfirmedReservations(listOf(RESERVATION_ID))
        assertThat(sagaSteps()).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
    }

    @Test
    fun 재고_호출이_실패해도_주문은_CANCELLED가_되고_재전달_때_상태_전이는_다시_하지_않는다() {
        val orderId = saveCancelRequestedOrder()
        doThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .doNothing()
            .whenever(inventoryCommandPort).cancelConfirmedReservations(any())

        consumer.handleCancellationResult(completedMessage(orderId))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(sagaSteps()).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
        consumer.handleCancellationResult(completedMessage(orderId))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(sagaLogCount()).isEqualTo(1)
        verifyNoNotificationPublished()
    }

    @Test
    fun 확정된_예약_취소가_성공한_뒤의_재전달은_재고를_다시_부르지_않는다() {
        val orderId = saveCancelRequestedOrder()

        consumer.handleCancellationResult(completedMessage(orderId))
        assertThatCode { consumer.handleCancellationResult(completedMessage(orderId)) }
            .doesNotThrowAnyException()

        verify(inventoryCommandPort, times(1)).cancelConfirmedReservations(listOf(RESERVATION_ID))
        verifyNoNotificationPublished()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(sagaSteps()).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
    }

    private fun saveCancelRequestedOrder(): Long {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        order.updateStatus(OrderStatus.CANCEL_REQUESTED)
        val orderId = orderRepository.save(order).id!!
        orderItemRepository.save(
            OrderItem.create(
                orderId = orderId,
                sellerId = 1L,
                productId = 100L,
                productName = "상품-100",
                productPrice = BigDecimal("25000"),
                quantity = 2,
                reservationId = RESERVATION_ID
            )
        )
        return orderId
    }

    private fun completedMessage(orderId: Long): String = objectMapper.writeValueAsString(
        mapOf(
            "eventType" to "PaymentCancellationCompleted",
            "eventId" to EVENT_ID,
            "orderId" to orderId,
            "paymentId" to 1L
        )
    )

    private fun verifyNoNotificationPublished() {
        verify(transactionalEventPublisher, never()).publishEvent(
            any(), any(), any(), any(), eq(KafkaTopics.NOTIFICATION), any()
        )
    }

    private fun orderStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    private fun sagaLogCount(): Int =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM saga_event_logs WHERE event_id = ?", Int::class.java, EVENT_ID
        )!!

    private fun sagaSteps(): List<String> =
        jdbcTemplate.queryForList(
            "SELECT s.step FROM saga_event_log_steps s JOIN saga_event_logs l ON l.id = s.saga_event_log_id WHERE l.event_id = ?",
            String::class.java,
            EVENT_ID
        )

    companion object {
        private const val BUYER_ID = 10L
        private const val EVENT_ID = "cancel-completed-retry-1"
        private const val RESERVATION_ID = "11111111-1111-1111-1111-111111111111"
    }
}
