package com.hoppingmall.outbox.scheduler

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import com.hoppingmall.outbox.support.MySqlContainerSupport
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.domain.EntityScan
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.context.annotation.Configuration
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.core.KafkaOperations
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("변환에 실패한 아웃박스 행의 재시도 소진: 고치기 전 지금 동작")
@DisplayNameGeneration(ReplaceUnderscores::class)
@DataJpaTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ContextConfiguration(classes = [OutboxConversionFailureRetryMySqlTest.TestConfig::class])
class OutboxConversionFailureRetryMySqlTest {

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val objectMapper = ObjectMapper()
    private val stoppedClock: Clock = Clock.fixed(Instant.now(), ZoneId.systemDefault())

    @AfterEach
    fun tearDown() {
        jdbcTemplate.update("DELETE FROM outbox_events")
    }

    @Test
    fun 지금은_모르는_타입의_행이_기다림_없이_연달아_세_회차에_선점되어_발행_대상에서_빠진다() {
        insert(Seed("unknown", UNKNOWN_TYPE, payment("unknown")))
        val instance = instance()

        val afterEachRound = (1..3).map {
            instance.publisher.publishPendingEvents()
            row("unknown")
        }
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(afterEachRound[0], retryCount = 1, error = UNKNOWN_TYPE_ERROR)
        assertFailedWithRetriesLeft(afterEachRound[1], retryCount = 2, error = UNKNOWN_TYPE_ERROR)
        assertParked(afterEachRound[2], error = UNKNOWN_TYPE_ERROR)
        assertThat(row("unknown")).isEqualTo(afterEachRound[2])
        assertThat(instance.failedCount()).isEqualTo(3.0)
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    fun 지금은_필수_필드가_빠진_행이_기다림_없이_연달아_세_회차에_선점되어_발행_대상에서_빠진다() {
        insert(Seed("broken", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID))
        val instance = instance()

        val afterEachRound = (1..3).map {
            instance.publisher.publishPendingEvents()
            row("broken")
        }
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(afterEachRound[0], retryCount = 1, error = MISSING_FIELD_ERROR)
        assertFailedWithRetriesLeft(afterEachRound[1], retryCount = 2, error = MISSING_FIELD_ERROR)
        assertParked(afterEachRound[2], error = MISSING_FIELD_ERROR)
        assertThat(row("broken")).isEqualTo(afterEachRound[2])
        assertThat(instance.failedCount()).isEqualTo(3.0)
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    fun 지금은_한_묶음을_채운_100건이_모두_변환에_실패하면_한_번의_실행_안에서_세_번씩_선점되어_모두_발행_대상에서_빠진다() {
        insert((1..100).map { Seed("unknown$it", UNKNOWN_TYPE, payment("unknown$it")) })
        val instance = instance()

        instance.publisher.publishPendingEvents()

        assertThat(count("processed = true AND status = 'FAILED' AND retry_count = 3")).isEqualTo(100L)
        assertThat(instance.failedCount()).isEqualTo(300.0)
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    fun 지금은_변환에_실패한_행_뒤에_198건이_밀려_있으면_그_행이_한_번의_실행_안에서_세_번_선점되어_발행_대상에서_빠진다() {
        insert(
            listOf(Seed("broken", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID)) +
                (1..198).map { Seed("ok$it", KNOWN_TYPE, payment("ok$it")) }
        )
        val instance = instance()

        instance.publisher.publishPendingEvents()

        assertParked(row("broken"), error = MISSING_FIELD_ERROR)
        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(198L)
        assertThat(instance.kafka.sentKeys).hasSize(198).doesNotContain("broken")
        assertThat(instance.kafka.transactions.get()).isEqualTo(2)
        assertThat(instance.failedCount()).isEqualTo(3.0)
    }

    @Test
    fun 지금은_변환에_실패한_행_뒤에_99건만_밀려_있으면_한_번의_실행_안에서_두_번_선점되고_다음_실행에서_발행_대상에서_빠진다() {
        insert(
            listOf(Seed("broken", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID)) +
                (1..99).map { Seed("ok$it", KNOWN_TYPE, payment("ok$it")) }
        )
        val instance = instance()

        instance.publisher.publishPendingEvents()
        val afterFirstRun = row("broken")
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(afterFirstRun, retryCount = 2, error = MISSING_FIELD_ERROR)
        assertParked(row("broken"), error = MISSING_FIELD_ERROR)
        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(99L)
        assertThat(instance.kafka.transactions.get()).isEqualTo(1)
    }

    @Test
    fun 지금은_타입을_모르는_인스턴스가_세_번_선점하면_행이_발행_대상에서_빠지고_타입을_아는_인스턴스는_그_행을_받지_못한다() {
        insert(Seed("first", UNKNOWN_TYPE, payment("first")))
        val unaware = instance()
        val askedOfAware = mutableListOf<String>()
        val aware = instance(converterThatAlsoKnows(UNKNOWN_TYPE, askedOfAware))

        repeat(3) { unaware.publisher.publishPendingEvents() }
        val parked = row("first")
        aware.publisher.publishPendingEvents()
        insert(Seed("second", UNKNOWN_TYPE, payment("second")))
        aware.publisher.publishPendingEvents()

        assertParked(parked, error = UNKNOWN_TYPE_ERROR)
        assertThat(row("first")).isEqualTo(parked)
        assertThat(askedOfAware).containsExactly(payment("second"))
        assertThat(aware.kafka.sentKeys).containsExactly("second")
        assertThat(row("second")["status"]).isEqualTo("PUBLISHED")
        assertThat(unaware.kafka.transactions.get()).isZero()
    }

    @Test
    fun 지금은_타입을_모르는_인스턴스가_한_번_실패시킨_행을_타입을_아는_인스턴스가_기다림_없이_다음_회차에_선점해_발행한다() {
        insert(Seed("first", UNKNOWN_TYPE, payment("first")))
        val unaware = instance()
        val aware = instance(converterThatAlsoKnows(UNKNOWN_TYPE, mutableListOf()))

        unaware.publisher.publishPendingEvents()
        val failedOnce = row("first")
        aware.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(failedOnce, retryCount = 1, error = UNKNOWN_TYPE_ERROR)
        val published = row("first")
        assertThat(published["status"]).isEqualTo("PUBLISHED")
        assertThat(published["processed"]).isEqualTo(true)
        assertThat(published["retry_count"]).isEqualTo(1)
        assertThat(aware.kafka.sentKeys).containsExactly("first")
        assertThat(unaware.failedCount()).isEqualTo(1.0)
        assertThat(aware.failedCount()).isZero()
    }

    @Test
    fun 지금은_오래된_선점_복구가_다시_보내려던_행도_변환에_실패하면_재시도를_쓰고_이어지는_두_회차에_곧바로_선점되어_발행_대상에서_빠진다() {
        insertStaleClaim(Seed("stale", UNKNOWN_TYPE, payment("stale")))
        val instance = instance()

        OutboxMaintenanceScheduler(outboxEventRepository, instance.publisher, transactionManager).handleStaleEvents()
        val afterRecovery = row("stale")
        instance.publisher.publishPendingEvents()
        val afterNextRound = row("stale")
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(afterRecovery, retryCount = 1, error = UNKNOWN_TYPE_ERROR)
        assertFailedWithRetriesLeft(afterNextRound, retryCount = 2, error = UNKNOWN_TYPE_ERROR)
        assertParked(row("stale"), error = UNKNOWN_TYPE_ERROR)
        assertThat(instance.failedCount()).isEqualTo(3.0)
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    private fun assertFailedWithRetriesLeft(row: Map<String, Any?>, retryCount: Int, error: String) {
        assertThat(row["status"]).isEqualTo("FAILED")
        assertThat(row["processed"]).isEqualTo(false)
        assertThat(row["processed_at"]).isNull()
        assertThat(row["retry_count"]).isEqualTo(retryCount)
        assertThat(row["error_message"]).isEqualTo(error)
    }

    private fun assertParked(row: Map<String, Any?>, error: String) {
        assertThat(row["status"]).isEqualTo("FAILED")
        assertThat(row["processed"]).isEqualTo(true)
        assertThat(row["processed_at"]).isNotNull()
        assertThat(row["retry_count"]).isEqualTo(3)
        assertThat(row["error_message"]).isEqualTo("Max retries exceeded: $error")
    }

    private data class Seed(val key: String, val eventType: String, val eventData: String)

    private fun insert(vararg seeds: Seed) = insert(seeds.toList())

    private fun insert(seeds: List<Seed>) {
        val base = LocalDateTime.now().minusMinutes(1)
        jdbcTemplate.batchUpdate(
            "INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, event_data, topic, partition_key, " +
                "status, retry_count, created_at, updated_at, processed) VALUES ('Payment', ?, ?, ?, 'payment', ?, " +
                "'PENDING', 0, ?, ?, false)",
            seeds.mapIndexed { i, seed ->
                val at = Timestamp.valueOf(base.plusNanos((i + 1) * 1000L))
                arrayOf<Any>(seed.key, seed.eventType, seed.eventData, seed.key, at, at)
            }
        )
    }

    private fun insertStaleClaim(seed: Seed) {
        val createdAt = LocalDateTime.now().minusMinutes(30)
        jdbcTemplate.update(
            "INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, event_data, topic, partition_key, " +
                "status, retry_count, created_at, updated_at, processed) VALUES ('Payment', ?, ?, ?, 'payment', ?, " +
                "'RETRYING', 0, ?, ?, false)",
            seed.key,
            seed.eventType,
            seed.eventData,
            seed.key,
            Timestamp.valueOf(createdAt),
            Timestamp.valueOf(createdAt.plusSeconds(1))
        )
    }

    private fun row(key: String): Map<String, Any?> =
        jdbcTemplate.queryForMap("SELECT * FROM outbox_events WHERE partition_key = ?", key)

    private fun count(condition: String): Long =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE $condition", Long::class.java)!!

    private fun payment(transactionId: String): String =
        objectMapper.writeValueAsString(
            mapOf(
                "paymentId" to 1,
                "orderId" to 10,
                "userId" to 100,
                "amount" to "10000",
                "method" to "CREDIT_CARD",
                "status" to "SUCCESS",
                "transactionId" to transactionId,
                "completedAt" to "2026-12-25T10:00:00"
            )
        )

    private class Instance(
        val publisher: OutboxEventPublisher,
        val kafka: FakeKafka,
        private val registry: SimpleMeterRegistry
    ) {
        fun failedCount(): Double = registry.counter("outbox.event.failed.count").count()
    }

    private fun instance(converter: AvroEventConverter = AvroEventConverter(objectMapper)): Instance {
        val kafka = fakeKafka()
        val registry = SimpleMeterRegistry()
        val metrics = OutboxMetrics(registry, outboxEventRepository)
        val claimer = OutboxEventClaimer(outboxEventRepository, transactionManager, stoppedClock)
        val backoff = OutboxBrokerBackoff(metrics)
        val recorder = OutboxPublishResultRecorder(outboxEventRepository, metrics)
        val publisher = OutboxEventPublisher(
            outboxEventRepository,
            converter,
            transactionManager,
            backoff,
            OutboxPublisherStartupCheck(kafka.template, claimer),
            recorder,
            claimer,
            OutboxClaimedEventDeliverer(
                transactionManager, backoff, recorder, claimer, OutboxKafkaSender(kafka.template, claimer)
            )
        )
        return Instance(publisher, kafka, registry)
    }

    private fun converterThatAlsoKnows(eventType: String, asked: MutableList<String>): AvroEventConverter {
        val current = AvroEventConverter(objectMapper)
        val converter = Mockito.mock(AvroEventConverter::class.java)
        whenever(converter.convertJsonToAvro(any(), any())).thenAnswer { invocation ->
            val type = invocation.arguments[0] as String
            val data = invocation.arguments[1] as String
            asked.add(data)
            current.convertJsonToAvro(if (type == eventType) KNOWN_TYPE else type, data)
        }
        return converter
    }

    private class FakeKafka(
        val template: KafkaTemplate<String, Any>,
        val transactions: AtomicInteger,
        val sentKeys: MutableList<String>
    )

    @Suppress("UNCHECKED_CAST")
    private fun fakeKafka(): FakeKafka {
        val template = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, Any>
        val transactions = AtomicInteger()
        val sentKeys = mutableListOf<String>()
        whenever(template.send(any<String>(), any<String>(), any())).thenAnswer { invocation ->
            val topic = invocation.arguments[0] as String
            val key = invocation.arguments[1] as String
            sentKeys.add(key)
            CompletableFuture.completedFuture(
                SendResult<String, Any>(
                    ProducerRecord(topic, key, invocation.arguments[2]),
                    RecordMetadata(TopicPartition(topic, 0), 0L, 0, System.currentTimeMillis(), 0, 0)
                )
            )
        }
        whenever(template.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>()))
            .thenAnswer { invocation ->
                transactions.incrementAndGet()
                (invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>).doInOperations(template)
            }
        return FakeKafka(template, transactions, sentKeys)
    }

    @Configuration
    @EntityScan(basePackageClasses = [OutboxEvent::class])
    @EnableJpaRepositories(basePackageClasses = [OutboxEventRepository::class])
    class TestConfig

    companion object {
        private const val UNKNOWN_TYPE = "ShipmentDelayed"
        private const val UNKNOWN_TYPE_ERROR = "Unknown event type: ShipmentDelayed"
        private const val KNOWN_TYPE = "PaymentCompleted"
        private const val PAYMENT_WITHOUT_TRANSACTION_ID =
            """{"paymentId":1,"orderId":10,"userId":100,"amount":"10000","method":"CREDIT_CARD","status":"SUCCESS","completedAt":"2026-12-25T10:00:00"}"""
        private const val MISSING_FIELD_ERROR = "Missing required field: PaymentCompleted.transactionId"

        @JvmStatic
        @DynamicPropertySource
        fun mysqlProperties(registry: DynamicPropertyRegistry) {
            MySqlContainerSupport.register(registry, "outbox_conversion_failure_test")
        }
    }
}
