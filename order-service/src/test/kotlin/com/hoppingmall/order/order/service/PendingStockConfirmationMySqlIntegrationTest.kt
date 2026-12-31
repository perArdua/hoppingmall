package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.support.MySqlJpaTestSupport
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("결제는 끝났지만 재고 확정이 끝나지 않은 주문 지표 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PendingStockConfirmationMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    private val meterRegistry = SimpleMeterRegistry()

    private val refresher by lazy {
        StockConfirmationMetricsRefresher(sagaEventLogRepository, StockConfirmationMetrics(meterRegistry))
    }

    @BeforeEach
    fun setUp() {
        listOf("saga_event_log_steps", "saga_event_logs", "orders").forEach { jdbcTemplate.update("DELETE FROM $it") }
    }

    @Test
    fun 기다리는_주문이_없으면_건수와_나이가_0이다() {
        refresher.refresh()

        assertThat(gauge(PENDING_COUNT)).isZero()
        assertThat(gauge(OLDEST_AGE)).isZero()
    }

    @Test
    fun 결제된_주문_가운데_열린_결제_완료_행만_세고_가장_오래된_나이를_준다() {
        saveSaga("paid", saveOrder("PAID"), minutesAgo = 2)
        saveSaga("shipped", saveOrder("SHIPPED"), minutesAgo = 4)
        saveSaga("delivered", saveOrder("DELIVERED"), minutesAgo = 3) { it.claimTimeout() }
        saveSaga("cancel-failed", saveOrder("CANCEL_FAILED"), minutesAgo = 3)
        saveSaga("cancelled", saveOrder("CANCELLED"), minutesAgo = 60)
        saveSaga("timed-out", saveOrder("PAID"), minutesAgo = 60) { it.markAsTimedOut() }
        saveSaga("confirmed", saveOrder("PAID"), minutesAgo = 60) { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
        saveSaga("other-event", saveOrder("PAID"), minutesAgo = 60, eventType = "PAYMENT_CANCELLATION_FAILED")
        saveSaga("step-only", saveOrder("PAID"), minutesAgo = 60) { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
        jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = false WHERE event_id = 'step-only'")
        saveSaga("column-only", saveOrder("PAID"), minutesAgo = 60)
        jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = true WHERE event_id = 'column-only'")

        refresher.refresh()

        assertThat(gauge(PENDING_COUNT)).isEqualTo(4.0)
        assertThat(gauge(OLDEST_AGE)).isBetween(240.0, 270.0)
    }

    @Test
    fun 기다리던_주문이_모두_끝나면_다시_0이_된다() {
        saveSaga("paid", saveOrder("PAID"), minutesAgo = 2)
        refresher.refresh()
        assertThat(gauge(PENDING_COUNT)).isEqualTo(1.0)

        jdbcTemplate.update("UPDATE saga_event_logs SET timed_out = true")
        refresher.refresh()

        assertThat(gauge(PENDING_COUNT)).isZero()
        assertThat(gauge(OLDEST_AGE)).isZero()
    }

    @Test
    fun 끝난_결제_완료_행이_많아도_열린_행만_읽는다() {
        val orderIds = orderRepository.saveAll(List(FINISHED_ROWS + OPEN_ROWS) { Order.create(1L, BigDecimal("1000")) }).map { it.id!! }
        jdbcTemplate.update("UPDATE orders SET status = 'PAID'")
        sagaEventLogRepository.saveAll(orderIds.mapIndexed { index, orderId ->
            saga("saga-$index", orderId, minutesAgo = 10, eventType = "PAYMENT_COMPLETED").apply {
                if (index < FINISHED_ROWS) markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            }
        })
        jdbcTemplate.execute("ANALYZE TABLE saga_event_logs, orders")

        val plan = jdbcTemplate.queryForList("EXPLAIN " + pendingSql()).associateBy { it["table"] }
        refresher.refresh()

        assertThat(gauge(PENDING_COUNT)).isEqualTo(OPEN_ROWS.toDouble())
        assertThat(plan.getValue("s")["key"]).isEqualTo("idx_saga_open_timeout_scan")
        assertThat((plan.getValue("s")["rows"] as Number).toLong()).describedAs(plan.toString()).isLessThanOrEqualTo(OPEN_ROWS * 2L)
        assertThat(plan.getValue("o")["key"]).isEqualTo("PRIMARY")
    }

    private fun gauge(name: String): Double = meterRegistry.get(name).gauge().value()

    private fun saveOrder(status: String): Long {
        val orderId = orderRepository.save(Order.create(1L, BigDecimal("1000"))).id!!
        jdbcTemplate.update("UPDATE orders SET status = ? WHERE id = ?", status, orderId)
        return orderId
    }

    private fun saveSaga(
        eventId: String,
        orderId: Long,
        minutesAgo: Long,
        eventType: String = "PAYMENT_COMPLETED",
        change: (SagaEventLog) -> Unit = {}
    ) {
        sagaEventLogRepository.save(saga(eventId, orderId, minutesAgo, eventType).also(change))
    }

    private fun saga(eventId: String, orderId: Long, minutesAgo: Long, eventType: String) =
        SagaEventLog(
            eventId = eventId, eventType = eventType, orderId = orderId,
            createdAt = LocalDateTime.now().minusMinutes(minutesAgo)
        ).apply { markStepCompleted(SagaEventLog.LOCAL_COMPLETED) }

    private fun pendingSql(): String =
        SagaEventLogRepository::class.java.getMethod("findPendingStockConfirmation").getAnnotation(Query::class.java).value

    companion object {
        private const val PENDING_COUNT = "order.stock.confirmation.pending.count"
        private const val OLDEST_AGE = "order.stock.confirmation.oldest.age.seconds"
        private const val FINISHED_ROWS = 1000
        private const val OPEN_ROWS = 10
    }
}
