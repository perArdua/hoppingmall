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
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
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
            mock(), ObjectMapper(), kafkaEventMapper, transactionTemplate, mock()
        )
        timeoutScheduler = SagaTimeoutScheduler(
            sagaEventLogRepository, orderRepository, mock(), mock(), transactionTemplate, mock(), mock(), mock()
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
        assertThatThrownBy { consumer.handlePaymentCompleted(MESSAGE) }.hasMessageContaining("product에 닿지 않음")
        moveTo(OrderStatus.SHIPPED)
        runSchedulers()
        assertThat(confirmed).isEmpty()

        productAvailable = true
        runSchedulers()

        assertThat(orderStatus()).isEqualTo(OrderStatus.SHIPPED.name)
        assertThat(confirmed).containsExactly(RESERVATION_ID)
    }

    private fun runSchedulers() {
        timeoutScheduler.checkTimedOutSagas()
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
        private const val BUYER_ID = 10L
        private const val PAYMENT_ID = 100L
        private const val TRANSACTION_ID = "txn-1424"
        private const val RESERVATION_ID = "rsv-1424"
        private const val MESSAGE = "payment-completed"
    }
}
