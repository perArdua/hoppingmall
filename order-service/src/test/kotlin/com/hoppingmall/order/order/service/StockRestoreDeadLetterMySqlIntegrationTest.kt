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
        saveDeadLetter(orderId)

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

    private fun saveDeadLetter(orderId: Long) {
        dlqCommandService.saveDLQMessage(
            DeadLetterMessage(
                originalTopic = KafkaTopics.PAYMENT_COMPENSATION,
                originalPartition = 0,
                originalOffset = 1L,
                originalKey = orderId.toString(),
                originalValue = cancellationCompletedMessage(orderId, EVENT_ID),
                exception = "Listener failed",
                timestamp = System.currentTimeMillis(),
                consumerGroup = OrderConsumerGroups.ORDER_CANCELLATION_RESULT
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
        private const val EVENT_ID = "cancel-completed-dlq-1"
    }
}
