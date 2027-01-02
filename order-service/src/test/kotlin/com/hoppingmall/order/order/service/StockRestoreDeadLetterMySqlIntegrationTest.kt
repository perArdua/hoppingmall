package com.hoppingmall.order.order.service

import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.dlq.domain.DeadLetterMessage
import com.hoppingmall.dlq.domain.repository.DLQMessageRepository
import com.hoppingmall.dlq.metrics.DLQMetrics
import com.hoppingmall.dlq.publisher.NoOpDLQMessagePublisher
import com.hoppingmall.dlq.reprocess.DLQReprocessors
import com.hoppingmall.dlq.service.DLQCommandService
import com.hoppingmall.dlq.service.DLQScheduler
import com.hoppingmall.order.config.JpaConfig
import com.hoppingmall.order.config.OrderConsumerGroups
import com.hoppingmall.order.config.OrderDLQReprocessorConfig
import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

@DisplayName("재고 복원이 Kafka 재시도를 다 쓰고 DLQ로 간 뒤 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(
    JpaConfig::class,
    DLQCommandService::class,
    DLQReprocessors::class,
    NoOpDLQMessagePublisher::class,
    OrderDLQReprocessorConfig::class
)
class StockRestoreDeadLetterMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var dlqCommandService: DLQCommandService

    @Autowired
    private lateinit var dlqMessageRepository: DLQMessageRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var dataSource: DataSource

    @MockitoBean
    private lateinit var dlqMetrics: DLQMetrics

    @BeforeEach
    fun cleanDeadLetters() {
        jdbcTemplate.update("DELETE FROM dlq_messages")
    }

    @Test
    fun DLQ_재처리는_주문_취소와_복원_행을_함께_커밋하고_바로_재고를_돌린다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_CANCELLATION_RESULT,
            cancellationCompletedMessage(orderId, "cancel-completed-dlq-1")
        )

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
        assertThat(productServer.reservationStatus("rsv-paid")).isEqualTo("CANCELLED")
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun DLQ_재처리에서_결제_취소_보상으로_취소된_주문도_커밋된_뒤에_바로_재고를_돌린다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3))
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_SAGA,
            paymentCancelledMessage(orderId, "payment-cancelled-dlq-1")
        )

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun DLQ_재처리에서_재고_확정에_실패해_취소된_주문의_예약_id_없는_항목도_커밋된_뒤에_바로_돌린다() {
        val orderId = saveOrder(
            OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )
        saveDeadLetter(
            KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, paymentCompletedMessage(orderId, "txn-dlq-1")
        )
        productServer.answerNext(Answer.NOT_CONFIRMED)

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun DLQ_재처리가_주문을_잠그기를_기다리는_사이_배송이_시작되면_취소하지_않는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CONFIRMED"))
        shippingRepository.save(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "CJ대한통운", trackingNumber = "1234567890",
                recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울시"
            )
        )
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_SAGA,
            paymentCancelledMessage(orderId, "payment-cancelled-dlq-2")
        )
        givenPayment(orderId, "SUCCESS")

        replayWhileOrderLocked(orderId) {
            shippingCommandService.updateStatusByOrder(5L, orderId, OrderStatus.SHIPPED, false)
        }
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.SHIPPED.name)
        assertThat(restoration(orderId)).isNull()
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER - 3)
    }

    @Test
    fun DLQ_재처리가_주문을_잠그기를_기다리는_사이_사가_타임아웃이_취소를_끝내면_결제_역보상은_한_번만_요청한다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        saveTimedOutSaga(orderId)
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, paymentCompletedMessage(orderId, TRANSACTION_ID))

        replayWhileOrderLocked(orderId) {
            sagaTimeoutScheduler().checkTimedOutSagas()
            stockRestorationDelivery.deliver(orderId)
        }

        assertThat(publishedEventIds("PaymentReversalRequested")).hasSize(1)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_취소_실패의_DLQ_재처리가_주문을_잠그기를_기다리는_사이_주문이_취소되면_취소_실패로_덮어쓰지_않는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        ageOrder(orderId)
        givenPayment(orderId, "SUCCESS")
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_CANCELLATION_RESULT,
            cancellationFailedMessage(orderId, "cancel-failed-dlq-1")
        )

        replayWhileOrderLocked(orderId) {
            givenPayment(orderId, "CANCELLED")
            orderTimeoutScheduler.checkTimedOutOrders()
        }
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(publishedEventIds("OrderCancellationFailedNotificationRequested")).isEmpty()
        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 재처리의_재고_확정이_실패하면_메시지는_끝나고_다시_보내기가_이어받아_한_번만_취소한다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        val message = paymentCompletedMessage(orderId, TRANSACTION_ID)
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, message)
        productServer.defaultAnswer = Answer.REFUSE

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(deadLetters().single()).containsEntry("status", "PROCESSED").containsEntry("retry_count", 1)

        productServer.defaultAnswer = Answer.APPLY
        productServer.answerNext(Answer.NOT_CONFIRMED)
        passTime(60)
        liveOrderStockConfirmation().confirmDue()
        jdbcTemplate.update("UPDATE dlq_messages SET status = 'PENDING'")
        runDeadLetterRound()

        assertCancelledOnceWithReversal(orderId)
        assertThat(deadLetters().single()).containsEntry("status", "PROCESSED").containsEntry("retry_count", 2)
    }

    @Test
    fun 취소와_재고_복원이_끝난_뒤_재처리가_실패해도_다음_재처리는_재고를_다시_돌리지_않는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3))
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_SAGA,
            paymentCancelledMessage(orderId, "payment-cancelled-dlq-3")
        )
        doThrow(IllegalStateException("취소 커밋 뒤 실패")).doNothing().whenever(sagaCompensationMetrics).recordSuccess()

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(deadLetters().single()).containsEntry("status", "PENDING").containsEntry("retry_count", 1)

        runDeadLetterRound()
        runStockRestorationWhenDue()

        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(productServer.received.filter { it.contains("/increase") }).hasSize(1)
        verify(sagaCompensationMetrics, times(1)).recordTriggered()
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 처리는_끝났는데_DLQ_완료_표시가_되돌아가면_다음_재처리는_아무것도_다시_하지_않는다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, paymentCompletedMessage(orderId, TRANSACTION_ID))
        productServer.answerNext(Answer.NOT_CONFIRMED)
        val deadLetterId = jdbcTemplate.queryForObject("SELECT id FROM dlq_messages", Long::class.java)!!

        TransactionTemplate(transactionManager).execute { status ->
            assertThat(dlqCommandService.retryDLQMessage(deadLetterId)).isTrue()
            status.setRollbackOnly()
        }

        assertCancelledOnceWithReversal(orderId)
        assertThat(deadLetters().single()).containsEntry("status", "PENDING").containsEntry("retry_count", 0)
        val requestsToProduct = productServer.received.size

        runDeadLetterRound()

        assertCancelledOnceWithReversal(orderId)
        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
        assertThat(productServer.received).hasSize(requestsToProduct)
    }

    @Test
    fun 새_방식으로_반쯤_처리된_메시지를_한_트랜잭션으로_감싼_옛_방식이_이어받아도_한_번만_취소한다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        val message = paymentCompletedMessage(orderId, TRANSACTION_ID)
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, message)
        productServer.defaultAnswer = Answer.REFUSE
        runDeadLetterRound()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)

        productServer.defaultAnswer = Answer.APPLY
        productServer.answerNext(Answer.NOT_CONFIRMED)
        resetCircuitBreakers()
        TransactionTemplate(transactionManager).executeWithoutResult { orderSagaConsumer.handlePaymentCompleted(message) }
        runStockRestorationWhenDue()

        assertCancelledOnceWithReversal(orderId)
    }

    @Test
    fun 옛_방식이_되돌린_메시지를_새_방식이_이어받아도_한_번만_취소한다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        val message = paymentCompletedMessage(orderId, TRANSACTION_ID)
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, message)
        productServer.defaultAnswer = Answer.REFUSE
        TransactionTemplate(transactionManager).executeWithoutResult { transaction ->
            orderSagaConsumer.handlePaymentCompleted(message)
            transaction.setRollbackOnly()
        }
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAYING.name)

        productServer.defaultAnswer = Answer.APPLY
        productServer.answerNext(Answer.NOT_CONFIRMED)
        runDeadLetterRound()

        assertCancelledOnceWithReversal(orderId)
        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
    }

    @Test
    fun DLQ_재처리는_product를_기다리는_동안_주문을_잠그지_않고_연결을_세_개_쥔다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, paymentCompletedMessage(orderId, TRANSACTION_ID))
        val confirm = productServer.holdNextRequest()

        val round = executor.submit { runDeadLetterRound() }
        confirm.awaitArrival()
        val heldWhileWaiting = activeConnections()
        val lockable = TransactionTemplate(transactionManager).execute {
            jdbcTemplate.queryForList("SELECT id FROM orders WHERE id = ? FOR UPDATE NOWAIT", orderId).size
        }
        confirm.release()
        round.get(20, TimeUnit.SECONDS)

        assertThat(heldWhileWaiting).isEqualTo(3)
        assertThat(lockable).isEqualTo(1)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
    }

    @Test
    fun DLQ_재처리는_주문을_잠그는_트랜잭션_안에서_연결을_네_개까지_쥔다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, paymentCompletedMessage(orderId, TRANSACTION_ID))
        var heldByReplay = 0

        replayWhileOrderLocked(orderId) { heldByReplay = activeConnections() - 1 }

        assertThat(heldByReplay).isEqualTo(4)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
    }

    @Test
    fun 확정과_한_번의_DLQ_재처리가_실패해도_product가_시간_안에_돌아오면_취소하지_않고_확정한다() {
        val orderId = failConfirmationAndOneDeadLetterRetry()

        productServer.start()
        passTime(220)
        runSchedulers()

        assertConfirmedOnce(orderId)
    }

    @Test
    fun product가_5분을_넘겨_돌아와도_결제된_주문을_취소하지_않고_확정한다() {
        val orderId = failConfirmationAndOneDeadLetterRetry()

        passTime(600)
        runSchedulers()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)

        productServer.start()
        passTime(60)
        runSchedulers()

        assertConfirmedOnce(orderId)
    }

    private fun failConfirmationAndOneDeadLetterRetry(): Long {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        val message = paymentCompletedMessage(orderId, TRANSACTION_ID)
        productServer.stop()
        repeat(4) { orderSagaConsumer.handlePaymentCompleted(message) }
        saveDeadLetter(KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, message)
        passTime(90)
        runSchedulers()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        return orderId
    }

    private fun assertConfirmedOnce(orderId: Long) {
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(publishedEventIds("PaymentReversalRequested")).isEmpty()
        assertThat(restoration(orderId)).isNull()
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CONFIRMED")
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER - 3)
        assertThat(sagaSteps("payment-completed-$TRANSACTION_ID")).contains(SagaEventLog.REMOTE_COMPLETED)
    }

    private fun runSchedulers() {
        resetCircuitBreakers()
        DLQScheduler(dlqMessageRepository, dlqCommandService).autoRetryPendingMessages()
        liveOrderStockConfirmation().confirmDue()
        sagaTimeoutScheduler().checkTimedOutSagas()
    }

    private fun liveOrderStockConfirmation() = LiveOrderStockConfirmation(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
        TransactionTemplate(transactionManager), StockConfirmationMetrics(meterRegistry), orderSagaConsumer
    )

    private fun passTime(seconds: Long) {
        jdbcTemplate.update(
            "UPDATE saga_event_logs SET created_at = created_at - INTERVAL ? SECOND, next_confirm_at = next_confirm_at - INTERVAL ? SECOND",
            seconds, seconds
        )
        jdbcTemplate.update("UPDATE dlq_messages SET next_retry_at = next_retry_at - ?", seconds * 1000)
    }

    private fun activeConnections(): Int =
        dataSource.unwrap(HikariDataSource::class.java).hikariPoolMXBean.activeConnections

    private fun assertCancelledOnceWithReversal(orderId: Long) {
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(publishedEventIds("PaymentReversalRequested")).containsExactly("reversal-$TRANSACTION_ID")
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A)
    }

    private fun publishedEventIds(eventType: String): List<String> =
        mockingDetails(transactionalEventPublisher).invocations
            .filter { it.method.name == "publishEvent" && it.arguments[2] == eventType }
            .map { (it.arguments[3] as Map<*, *>)["eventId"].toString() }

    private fun replayWhileOrderLocked(orderId: Long, first: () -> Unit) {
        val enteredAt = AtomicLong()
        val round = TransactionTemplate(transactionManager).execute {
            orderRepository.lockById(orderId)
            val pending = executor.submit {
                enteredAt.set(System.currentTimeMillis())
                runDeadLetterRound()
            }
            awaitLockWait(pending, enteredAt, "DLQ 재처리", "orders")
            first()
            pending
        }!!
        round.get(20, TimeUnit.SECONDS)
    }

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository,
        paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
        stockRestorationRecorder, stockRestorationDelivery, paymentReturnRecorder = paymentReturnRecorder
    )

    private fun saveTimedOutSaga(orderId: Long) {
        val log = SagaEventLog(
            eventId = "payment-completed-$TRANSACTION_ID",
            eventType = "PAYMENT_COMPLETED",
            orderId = orderId,
            paymentId = PAYMENT_ID,
            paymentAmount = BigDecimal("50000"),
            createdAt = LocalDateTime.now().minusDays(1)
        )
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        sagaEventLogRepository.save(log)
    }

    private fun saveDeadLetter(topic: String, group: String, message: String) {
        dlqCommandService.saveDLQMessage(
            DeadLetterMessage(
                originalTopic = topic,
                originalPartition = 0,
                originalOffset = 1L,
                originalKey = "1",
                originalValue = message,
                exception = "Listener failed",
                timestamp = System.currentTimeMillis(),
                consumerGroup = group
            )
        )
    }

    private fun runDeadLetterRound() {
        jdbcTemplate.update("UPDATE dlq_messages SET next_retry_at = 0")
        resetCircuitBreakers()
        DLQScheduler(dlqMessageRepository, dlqCommandService).autoRetryPendingMessages()
    }

    private fun deadLetters(): List<Map<String, Any?>> =
        jdbcTemplate.queryForList("SELECT status, retry_count, notes FROM dlq_messages")

    companion object {
        private const val TRANSACTION_ID = "txn-dlq-replay-1"
    }
}
