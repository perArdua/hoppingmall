package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.support.MySqlJpaTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("취소되지 않은 주문의 재고 확정 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class LiveOrderStockConfirmationMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val inventoryCommandPort: InventoryCommandPort = mock()

    private val kafkaEventMapper: KafkaEventMapper = mock()

    private val confirmed = mutableSetOf<String>()

    private var productAvailable = true

    private lateinit var consumer: OrderSagaConsumer

    private lateinit var timeoutScheduler: SagaTimeoutScheduler

    private lateinit var confirmation: LiveOrderStockConfirmation

    @BeforeEach
    fun setUp() {
        listOf("saga_event_log_steps", "saga_event_logs", "order_items", "orders").forEach { jdbcTemplate.update("DELETE FROM $it") }
        whenever(inventoryCommandPort.confirmReservations(any())).thenAnswer {
            check(productAvailable) { "product에 닿지 않음" }
            confirmed.addAll(it.getArgument<List<String>>(0))
            true
        }
        whenever(kafkaEventMapper.readValue(eq(MESSAGE), eq(PaymentCompletedEvent::class.java))).thenAnswer {
            PaymentCompletedEvent(
                paymentId = PAYMENT_ID, orderId = orderId(), userId = BUYER_ID, amount = BigDecimal("30000"), transactionId = TRANSACTION_ID
            )
        }
        val transactionTemplate = TransactionTemplate(transactionManager)
        consumer = OrderSagaConsumer(
            sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort, mock(), mock(),
            mock(), ObjectMapper(), kafkaEventMapper, transactionTemplate, mock(), paymentReturnRecorder = mock()
        )
        timeoutScheduler = SagaTimeoutScheduler(
            sagaEventLogRepository, orderRepository, mock(), mock(), transactionTemplate, mock(), mock(), mock(), paymentReturnRecorder = mock()
        )
        confirmation = LiveOrderStockConfirmation(
            sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort, transactionTemplate, mock(), consumer
        )
    }

    @Test
    fun 시간_초과가_맡은_사이에_요청한_취소가_실패로_끝나도_살아_있는_주문의_재고를_확정한다() {
        savePaidOrder { it.claimTimeout() }
        moveTo(OrderStatus.CANCEL_REQUESTED)

        consumer.handlePaymentCompleted(MESSAGE)
        runSchedulers()
        assertThat(confirmed).isEmpty()

        moveTo(OrderStatus.CANCEL_FAILED)
        consumer.handlePaymentCompleted(MESSAGE)
        runSchedulers()

        assertThat(orderStatus()).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertThat(confirmed).containsExactly(RESERVATION_ID)
    }

    @Test
    fun product에_닿지_않는_사이에_배송이_시작된_주문의_재고를_닿게_된_뒤_확정한다() {
        savePaidOrder()
        productAvailable = false
        consumer.handlePaymentCompleted(MESSAGE)
        moveTo(OrderStatus.SHIPPED)
        runSchedulers()
        assertThat(confirmed).isEmpty()

        productAvailable = true
        jdbcTemplate.update("UPDATE saga_event_logs SET next_confirm_at = next_confirm_at - INTERVAL 1 MINUTE")
        runSchedulers()

        assertThat(orderStatus()).isEqualTo(OrderStatus.SHIPPED.name)
        assertThat(confirmed).containsExactly(RESERVATION_ID)
    }

    @Test
    fun 확정한_주문과_시간이_지나지_않은_주문은_다시_보내지_않는다() {
        savePaidOrder()
        moveTo(OrderStatus.DELIVERED)
        runSchedulers()
        runSchedulers()
        verify(inventoryCommandPort, times(1)).confirmReservations(listOf(RESERVATION_ID))

        jdbcTemplate.update("DELETE FROM saga_event_log_steps")
        jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = false, created_at = ?", LocalDateTime.now())
        runSchedulers()

        verify(inventoryCommandPort, times(1)).confirmReservations(listOf(RESERVATION_ID))
    }

    @Test
    fun product에_닿지_않아_밀린_주문이_상한보다_많아도_취소할_주문의_시간_초과_처리를_막지_않는다() {
        savePaidOrder()
        val liveOrderIds = orderRepository.saveAll(List(LIVE_ORDERS) { Order.create(BUYER_ID, BigDecimal("1000")) }).map { it.id!! }
        jdbcTemplate.update("UPDATE orders SET status = 'SHIPPED' WHERE total_amount = 1000")
        sagaEventLogRepository.saveAll(liveOrderIds.map {
            SagaEventLog(
                eventId = "live-$it", eventType = "PAYMENT_COMPLETED", orderId = it, createdAt = LocalDateTime.now().minusHours(1)
            ).apply { markStepCompleted(SagaEventLog.LOCAL_COMPLETED) }
        })

        assertThat(sagaEventLogRepository.findTimedOutSagas(LocalDateTime.now().minusMinutes(5), LocalDateTime.now().minusMinutes(5)).map { it.eventId })
            .containsExactly("payment-completed-$TRANSACTION_ID")
        assertThat(sagaEventLogRepository.findDueConfirmations(LocalDateTime.now(), LocalDateTime.now(), 100)).hasSize(100)
    }

    @Test
    fun 결제된_주문은_5분이_아니라_23시간이_지나야_시간_초과로_찾는다() {
        savePaidOrder()
        assertThat(timedOutEventIds()).isEmpty()

        jdbcTemplate.update("UPDATE saga_event_logs SET created_at = ?", LocalDateTime.now().minusHours(24))
        assertThat(timedOutEventIds()).containsExactly("payment-completed-$TRANSACTION_ID")
    }

    private fun timedOutEventIds(): List<String> =
        sagaEventLogRepository.findTimedOutSagas(LocalDateTime.now().minusMinutes(5), LocalDateTime.now().minusHours(23)).map { it.eventId }

    private fun runSchedulers() {
        timeoutScheduler.checkTimedOutSagas()
        confirmation.confirmDue()
    }

    private fun savePaidOrder(change: (SagaEventLog) -> Unit = {}) {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("30000"))
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        val orderId = orderRepository.save(order).id!!
        orderItemRepository.save(
            OrderItem.create(
                orderId = orderId, sellerId = 2L, productId = 3L, productName = "상품", productPrice = BigDecimal("10000"),
                quantity = 3, reservationId = RESERVATION_ID
            )
        )
        sagaEventLogRepository.save(
            SagaEventLog(
                eventId = "payment-completed-$TRANSACTION_ID", eventType = "PAYMENT_COMPLETED", orderId = orderId,
                paymentId = PAYMENT_ID, paymentAmount = BigDecimal("30000"), createdAt = LocalDateTime.now().minusMinutes(10)
            ).apply { markStepCompleted(SagaEventLog.LOCAL_COMPLETED) }.also(change)
        )
    }

    private fun moveTo(status: OrderStatus) {
        jdbcTemplate.update("UPDATE orders SET status = ?", status.name)
    }

    private fun orderId(): Long = jdbcTemplate.queryForObject("SELECT id FROM orders", Long::class.java)!!

    private fun orderStatus(): String = jdbcTemplate.queryForObject("SELECT status FROM orders", String::class.java)!!

    companion object {
        private const val LIVE_ORDERS = 101
        private const val BUYER_ID = 10L
        private const val PAYMENT_ID = 100L
        private const val TRANSACTION_ID = "txn-1424"
        private const val RESERVATION_ID = "rsv-1424"
        private const val MESSAGE = "payment-completed"
    }
}
