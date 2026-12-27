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
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean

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

    @MockitoBean
    private lateinit var dlqMetrics: DLQMetrics

    @BeforeEach
    fun cleanDeadLetters() {
        jdbcTemplate.update("DELETE FROM dlq_messages")
    }

    @Test
    fun DLQ_재처리는_주문_취소와_복원_행을_함께_커밋하고_재고는_그_뒤에_스케줄러가_돌린다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_CANCELLATION_RESULT,
            cancellationCompletedMessage(orderId, "cancel-completed-dlq-1")
        )

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(deadLetters().single()["status"]).isEqualTo("PROCESSED")
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        assertThat(productServer.received).isEmpty()

        runStockRestorationWhenDue()

        assertThat(productServer.reservationStatus("rsv-paid")).isEqualTo("CANCELLED")
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun DLQ_재처리에서_결제_취소_보상으로_취소된_주문도_커밋된_뒤에_스케줄러가_재고를_돌린다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3))
        saveDeadLetter(
            KafkaTopics.PAYMENT_COMPENSATION, OrderConsumerGroups.ORDER_SAGA,
            paymentCancelledMessage(orderId, "payment-cancelled-dlq-1")
        )

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        assertThat(productServer.received).isEmpty()
        runStockRestorationWhenDue()
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun DLQ_재처리에서_재고_확정에_실패해_취소된_주문의_예약_id_없는_항목도_커밋된_뒤에_스케줄러가_돌린다() {
        val orderId = saveOrder(
            OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )
        saveDeadLetter(
            KafkaTopics.PAYMENT, OrderConsumerGroups.ORDER_SAGA, paymentCompletedMessage(orderId, "txn-dlq-1")
        )
        productServer.answerNext(Answer.NOT_CONFIRMED)

        runDeadLetterRound()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        assertThat(productServer.received).noneMatch { it.contains("/increase") }
        runStockRestorationWhenDue()
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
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
}
