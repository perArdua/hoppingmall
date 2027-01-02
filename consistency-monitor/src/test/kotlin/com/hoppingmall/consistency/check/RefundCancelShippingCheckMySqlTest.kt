package com.hoppingmall.consistency.check

import com.hoppingmall.consistency.invariant.InvariantCatalog
import com.hoppingmall.consistency.source.SourceDatabases
import com.hoppingmall.consistency.support.FlywaySchemas
import com.hoppingmall.consistency.support.InvariantFixture
import com.hoppingmall.consistency.support.InvariantFixture.Companion.DAY
import com.hoppingmall.consistency.support.InvariantFixture.Companion.REFUND_STEPS
import com.hoppingmall.consistency.support.MonitorSources
import com.hoppingmall.consistency.support.MySqlContainerSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

@DisplayName("환불·취소·배송이 어긋나거나 오래 멈춘 경우의 점검 (실제 MySQL, Flyway 스키마)")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundCancelShippingCheckMySqlTest {

    private val properties = MonitorSources.properties(
        URLS, MySqlContainerSupport.username, MySqlContainerSupport.password, chunkSize = 3, lookupBatchSize = 2
    )
    private val sources = SourceDatabases(properties)
    private val catalog = InvariantCatalog(DefaultResourceLoader(), properties)
    private val checks = InvariantChecks(catalog, sources, properties)
    private val definitions = catalog.definitions.associateBy { it.id }
    private val jdbc = URLS.mapValues { (_, url) ->
        JdbcTemplate(DriverManagerDataSource(url, MySqlContainerSupport.username, MySqlContainerSupport.password))
    }
    private val fixture = InvariantFixture { jdbc.getValue(it) }

    @BeforeEach
    fun setUp() {
        MIGRATED.forEach { source -> InvariantFixture.TABLES.getValue(source).forEach { jdbc.getValue(source).execute("DELETE FROM $it") } }
    }

    @AfterEach
    fun tearDown() {
        sources.close()
    }

    private fun recent(id: String, openKeys: List<String> = emptyList()): CheckResult =
        checks.recent(definitions.getValue(id)) { openKeys }

    private fun recentKeys(id: String, openKeys: List<String> = emptyList()): List<String> =
        recent(id, openKeys).rows.map { it.values.first().toString() }

    private fun sweepKeys(id: String): List<String> {
        val keys = mutableListOf<String>()
        checks.sweep(definitions.getValue(id)) { rows -> rows.forEach { keys += it.values.first().toString() } }
        return keys
    }

    @Test
    fun 거절된_환불에_결제_쪽_처리_기록이_있으면_INV_15가_최근_검사와_전체_훑기에서_모두_잡는다() {
        fixture.refund(1, 11, "REJECTED")
        fixture.refundCompletedEvent(1, 1, processedSecondsAgo = 60)
        fixture.refundLog(1, 11)
        fixture.refund(2, 12, "REJECTED")
        fixture.refundCompletedEvent(2, 2, processedSecondsAgo = 60)
        fixture.refund(3, 13, "COMPLETED", completedMinutesAgo = 1)
        fixture.refundCompletedEvent(3, 3, processedSecondsAgo = 60)
        fixture.refundLog(3, 13)

        assertThat(recentKeys("INV-15")).containsExactly("1")
        assertThat(sweepKeys("INV-15")).containsExactly("1")
    }

    @Test
    fun 오래전에_거절로_덮인_환불은_outbox가_지워졌어도_INV_15의_전체_훑기가_잡는다() {
        fixture.refund(1, 11, "REJECTED")
        fixture.refundLog(1, 11)

        assertThat(recentKeys("INV-15")).isEmpty()
        assertThat(sweepKeys("INV-15")).containsExactly("1")
        assertThat(recentKeys("INV-15", listOf("1"))).containsExactly("1")
    }

    @ParameterizedTest
    @MethodSource("requiredSteps")
    fun 완료된_환불의_필수_단계가_하나라도_빠지면_INV_16이_잡는다(missing: String) {
        fixture.refund(1, 11, "COMPLETED", completedMinutesAgo = 11)
        fixture.refundCompletedEvent(1, 1, createdMinutesAgo = 11, processedSecondsAgo = 600)
        fixture.refundLog(1, 11, REFUND_STEPS - missing + listOf("$missing:0", "COUPON_RESTORED"))
        fixture.refund(2, 12, "COMPLETED", completedMinutesAgo = 11)
        fixture.refundCompletedEvent(2, 2, createdMinutesAgo = 11, processedSecondsAgo = 600)
        fixture.refundLog(2, 12)

        val rows = recent("INV-16").rows

        assertThat(rows.map { it["refund_id"] }).containsExactly(1L)
        assertThat(rows.single()["done_steps"].toString().split(',')).containsExactlyInAnyOrderElementsOf(REFUND_STEPS - missing)
        assertThat(sweepKeys("INV-16")).containsExactly("1")
    }

    @Test
    fun 완료_이벤트가_발행되지_않았거나_결제_쪽_기록이_없어도_INV_16이_잡고_기간_안이면_지나친다() {
        fixture.refund(1, 11, "COMPLETED", completedMinutesAgo = 11)
        fixture.refundCompletedEvent(1, 1, createdMinutesAgo = 11)
        fixture.refund(2, 12, "COMPLETED", completedMinutesAgo = 11)
        fixture.refundCompletedEvent(2, 2, createdMinutesAgo = 11, processedSecondsAgo = 600)
        fixture.refund(3, 13, "COMPLETED", completedMinutesAgo = 9)
        fixture.refundCompletedEvent(3, 3, createdMinutesAgo = 9)
        fixture.refund(4, 14, "REJECTED")

        assertThat(recentKeys("INV-16")).containsExactlyInAnyOrder("1", "2")
        assertThat(sweepKeys("INV-16")).containsExactlyInAnyOrder("1", "2")
    }

    @Test
    fun 결제_쪽이_단계를_적기_전에_끝난_환불은_기록이_없어도_INV_16이_보지_않는다() {
        fixture.refund(1, 11, "COMPLETED", completedMinutesAgo = 11)
        fixture.refund(2, 12, "COMPLETED", completedMinutesAgo = 11)
        completedAt(1, "2026-03-18 23:55:30")
        completedAt(2, "2026-03-18 23:55:31")

        assertThat(sweepKeys("INV-16")).containsExactly("2")
        assertThat(recentKeys("INV-16", listOf("1", "2"))).containsExactly("2")
    }

    @Test
    fun 같은_단계가_두_번_적혀도_INV_16은_한_번으로_센다() {
        fixture.refund(1, 11, "COMPLETED", completedMinutesAgo = 11)
        fixture.refundLog(1, 11, REFUND_STEPS - "ORDER_CANCELLED" + "PAYMENT_UPDATED")
        fixture.refund(2, 12, "COMPLETED", completedMinutesAgo = 11)
        fixture.refundLog(2, 12, REFUND_STEPS + "PAYMENT_UPDATED")

        assertThat(sweepKeys("INV-16")).containsExactly("1")
    }

    @Test
    fun 열린_INV_16은_최근_구간을_지나도_다시_확인하고_단계가_끝나면_닫을_수_있다() {
        fixture.refund(1, 11, "COMPLETED", completedMinutesAgo = 300)
        fixture.refundLog(1, 11, REFUND_STEPS - "ORDER_CANCELLED")

        assertThat(recentKeys("INV-16")).isEmpty()
        assertThat(recentKeys("INV-16", listOf("1"))).containsExactly("1")

        jdbc.getValue("payment").update("INSERT INTO refund_event_log_steps (refund_event_log_id, step) VALUES (1001, 'ORDER_CANCELLED')")
        val result = recent("INV-16", listOf("1"))

        assertThat(result.rows).isEmpty()
        assertThat(result.covers("1")).isTrue()
    }

    @Test
    fun 답_없는_환불_신청은_7일이_지나면_INV_17이_잡는다() {
        fixture.refund(1, 11, "REQUESTED", createdMinutesAgo = 7 * DAY + 1)
        fixture.refund(2, 12, "REQUESTED", createdMinutesAgo = 7 * DAY - 5)
        fixture.refund(3, 13, "REJECTED", createdMinutesAgo = 30 * DAY)
        fixture.refund(4, 14, "COMPLETED", createdMinutesAgo = 30 * DAY, completedMinutesAgo = 20 * DAY)
        fixture.refund(5, 15, "REQUESTED", createdMinutesAgo = 30 * DAY, deleted = true)

        assertThat(sweepKeys("INV-17")).containsExactly("1")
        assertThat(recentKeys("INV-17", listOf("1", "3"))).containsExactly("1")
    }

    @Test
    fun 취소_요청은_30분_취소_실패는_하루가_지나면_INV_18이_잡는다() {
        fixture.order(1, "CANCEL_REQUESTED", updatedMinutesAgo = 31)
        fixture.order(2, "CANCEL_REQUESTED", updatedMinutesAgo = 29)
        fixture.order(3, "CANCEL_FAILED", updatedMinutesAgo = DAY + 1)
        fixture.order(4, "CANCEL_FAILED", updatedMinutesAgo = DAY - 5)
        fixture.order(5, "CANCELLED", updatedMinutesAgo = 30 * DAY)
        fixture.order(6, "CANCEL_REQUESTED", updatedMinutesAgo = 31, deleted = true)

        assertThat(recentKeys("INV-18")).containsExactlyInAnyOrder("1", "3")
    }

    @Test
    fun 환불된_주문의_배송이_14일_넘게_가는_중이면_INV_19가_잡는다() {
        fixture.order(11, "REFUNDED")
        fixture.shipping(1, 11, "IN_TRANSIT", updatedMinutesAgo = 14 * DAY + 1)
        fixture.order(12, "REFUNDED")
        fixture.shipping(2, 12, "IN_TRANSIT", updatedMinutesAgo = 14 * DAY - 5)
        fixture.order(13, "SHIPPED")
        fixture.shipping(3, 13, "IN_TRANSIT", updatedMinutesAgo = 20 * DAY)
        fixture.order(14, "REFUNDED")
        fixture.shipping(4, 14, "DELIVERED", updatedMinutesAgo = 20 * DAY)

        assertThat(sweepKeys("INV-19")).containsExactly("11")
        assertThat(recentKeys("INV-19", listOf("11", "14"))).containsExactly("11")
    }

    @Test
    fun 발행에_실패한_채_남은_outbox_이벤트를_두_DB에서_INV_20이_잡는다() {
        MIGRATED.forEach { source ->
            fixture.outboxEvent(source, 1, "RefundCompleted", "1", "t", "FAILED", "{}", processedSecondsAgo = 70, updatedSecondsAgo = 70)
            fixture.outboxEvent(source, 2, "RefundCompleted", "2", "t", "FAILED", "{}", updatedSecondsAgo = 70)
            fixture.outboxEvent(source, 3, "RefundCompleted", "3", "t", "FAILED", "{}", processedSecondsAgo = 20, updatedSecondsAgo = 20)
            fixture.outboxEvent(source, 4, "RefundCompleted", "4", "t", "PUBLISHED", "{}", processedSecondsAgo = 70, updatedSecondsAgo = 70)
            fixture.outboxEvent(source, 5, "RefundCompleted", "5", "t", "RETRYING", "{}", updatedSecondsAgo = 70)
        }

        assertThat(recentKeys("INV-20")).containsExactlyInAnyOrder(
            "order_db.outbox_events:1", "order_db.outbox_events:2", "payment_db.outbox_events:1", "payment_db.outbox_events:2"
        )
    }

    @Test
    fun 매_주기에_도는_새_점검_문장은_큰_표_전체를_읽지_않는다() {
        seedLargeTables()
        val everyCycle = NEW_IDS.map(definitions::getValue).flatMap { definition ->
            definition.statements.filterNot { it.name.startsWith(CrossSourceCheck.SWEEP) }.map { definition.id to it }
        }

        val fullReads = everyCycle.flatMap { (id, statement) ->
            val sql = statement.sql.replace(":windowMinutes", "10").replace(":ids", "3, 5, 7")
            jdbc.getValue(statement.source).queryForList("EXPLAIN $sql")
                .filter { it["type"] in setOf("ALL", "index") }
                .map { "$id ${statement.name}: ${it["table"]} ${it["type"]} key=${it["key"]}" }
        }

        assertThat(everyCycle).hasSize(11)
        assertThat(fullReads).isEmpty()
    }

    private fun completedAt(refundId: Long, completedAt: String) {
        jdbc.getValue("order").update("UPDATE refunds SET completed_at = ? WHERE id = ?", completedAt, refundId)
    }

    private fun seedLargeTables() {
        val numbers = "WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1000)"
        val order = jdbc.getValue("order")
        val payment = jdbc.getValue("payment")
        order.update(
            "INSERT INTO orders (id, buyer_id, status, total_amount, cancel_retry_count, created_at, updated_at) " +
                "$numbers SELECT i, 1, IF(i % 100 = 0, 'CANCEL_FAILED', 'DELIVERED'), 1000, 0, NOW(6) - INTERVAL i HOUR, NOW(6) - INTERVAL i HOUR FROM n"
        )
        order.update(
            "INSERT INTO refunds (id, order_id, payment_id, buyer_id, seller_id, status, reason, is_full_refund, refund_amount, " +
                "return_shipping_fee, point_refund_amount, created_at, updated_at, completed_at) " +
                "$numbers SELECT i, i, i, 1, 1, 'COMPLETED', 'CHANGE_OF_MIND', 1, 1000, 0, 0, NOW(6) - INTERVAL i HOUR, NOW(6), NOW(6) - INTERVAL i HOUR FROM n"
        )
        order.update(
            "INSERT INTO shippings (id, order_id, buyer_id, status, carrier_name, recipient_address, recipient_name, recipient_phone, " +
                "tracking_number, created_at, updated_at) " +
                "$numbers SELECT i, i, 1, 'DELIVERED', 'c', 'a', 'n', 'p', CONCAT('t-', i), NOW(6), NOW(6) FROM n"
        )
        payment.update(
            "INSERT INTO refund_event_logs (id, refund_id, order_id, event_id, event_type, created_at) " +
                "$numbers SELECT i, i, i, CONCAT('e-', i), 'REFUND_COMPLETED', NOW(6) FROM n"
        )
        payment.update(
            "INSERT INTO refund_event_log_steps (refund_event_log_id, step) SELECT l.id, s.step FROM refund_event_logs l " +
                "JOIN (${REFUND_STEPS.joinToString(" UNION ALL ") { "SELECT '$it' AS step" }}) s"
        )
        listOf(order, payment).forEach { target ->
            target.update(
                "INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, event_data, topic, status, processed, retry_count, " +
                    "created_at, updated_at, processed_at) " +
                    "$numbers SELECT i, 'Refund', i, 'RefundCompleted', '{}', 't', 'PUBLISHED', 1, 0, " +
                    "NOW(6) - INTERVAL i HOUR, NOW(6) - INTERVAL i HOUR, NOW(6) - INTERVAL i HOUR FROM n"
            )
        }
        order.queryForList("ANALYZE TABLE orders, refunds, shippings, outbox_events")
        payment.queryForList("ANALYZE TABLE refund_event_logs, refund_event_log_steps, outbox_events")
    }

    companion object {
        private val NEW_IDS = listOf("INV-15", "INV-16", "INV-17", "INV-18", "INV-19", "INV-20")
        private val MIGRATED = listOf("order", "payment")
        private val URLS: Map<String, String> =
            MonitorSources.SOURCES.associateWith { MySqlContainerSupport.jdbcUrl("refund_cancel_${it}_db") }

        @JvmStatic
        fun requiredSteps(): List<String> = REFUND_STEPS

        @JvmStatic
        @BeforeAll
        fun migrate() {
            MIGRATED.forEach { source ->
                FlywaySchemas.migrate(
                    URLS.getValue(source),
                    MySqlContainerSupport.username,
                    MySqlContainerSupport.password,
                    FlywaySchemas.serviceOfSource.getValue(source)
                )
            }
        }
    }
}
