package com.hoppingmall.outbox.scheduler

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import com.hoppingmall.outbox.service.OutboxEventService
import com.hoppingmall.outbox.service.OutboxEventWriter
import com.hoppingmall.outbox.support.MySqlContainerSupport
import org.apache.avro.generic.GenericRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.TimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.AdditionalAnswers
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.domain.EntityScan
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.context.annotation.Configuration
import org.springframework.dao.CannotAcquireLockException
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.kafka.core.KafkaOperations
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DisplayName("같은 키의 아웃박스 행이 저장한 순서와 다르게 나가는 네 경우의 지금 동작")
@DisplayNameGeneration(ReplaceUnderscores::class)
@DataJpaTest(properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ContextConfiguration(classes = [OutboxPerKeyOrderMySqlTest.TestConfig::class])
class OutboxPerKeyOrderMySqlTest {

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val objectMapper = ObjectMapper()
    private val partitionLog = CopyOnWriteArrayList<Appended>()
    private val storedAt: LocalDateTime = LocalDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS)

    @AfterEach
    fun tearDown() {
        jdbcTemplate.update("DELETE FROM outbox_events")
    }

    @Test
    fun 이_인스턴스가_모르는_타입의_앞_행은_미뤄지고_같은_키의_뒤_행이_먼저_나가며_앞_행은_기다린_뒤_타입을_아는_인스턴스가_보내_순서가_뒤집힌다() {
        val first = store(FIRST, storedAt, eventType = TYPE_ONLY_NEW_VERSION_KNOWS)
        val second = store(SECOND, storedAt.plusSeconds(1))
        val clock = MutableClock(Instant.now())
        val oldVersion = instance("old", claimClock = clock)
        val newVersion = instance("new", converterThatAlsoKnows(TYPE_ONLY_NEW_VERSION_KNOWS), claimClock = clock)
        val claimAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)

        oldVersion.publisher.publishPendingEvents()
        newVersion.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "old"))
        assertThat(state(first)).isEqualTo(RowState("PENDING", 0, false))
        assertThat(nextAttemptAt(first)).isEqualTo(claimAt.plus(Duration.ofMillis(CONVERSION_RETRY_WAIT_MS)))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        clock.advanceMillis(CONVERSION_RETRY_WAIT_MS)
        newVersion.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(SECOND, TOPIC, KEY, "old"),
            Delivered(FIRST, TOPIC, KEY, "new")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 앞_행이_변환에_실패하면_같은_키의_뒤_행이_먼저_나가고_앞_행은_기다려_다시_시도해도_세_번_만에_발행_대상에서_빠진다() {
        val first = store(FIRST, storedAt, eventData = PAYMENT_WITHOUT_TRANSACTION_ID)
        val second = store(SECOND, storedAt.plusSeconds(1))
        val clock = MutableClock(Instant.now())
        val instance = instance("A", claimClock = clock)
        val claimAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)

        instance.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "A"))
        assertThat(state(first)).isEqualTo(RowState("FAILED", 1, false))
        assertThat(nextAttemptAt(first)).isEqualTo(claimAt.plus(Duration.ofMillis(CONVERSION_RETRY_WAIT_MS)))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        repeat(2) {
            clock.advanceMillis(CONVERSION_RETRY_WAIT_MS)
            instance.publisher.publishPendingEvents()
        }

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "A"))
        assertThat(state(first)).isEqualTo(RowState("FAILED", 3, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 선점한_인스턴스가_보내기_전에_죽으면_뒤에_저장된_같은_키의_행이_먼저_나가고_앞_행은_오래된_선점_복구_때_나가_순서가_뒤집힌다() {
        val first = store(FIRST, storedAt)
        val dying = instance("A")
        dying.kafka.beforeSend = { throw InstanceDied() }
        val survivor = instance("B")

        assertThatThrownBy { dying.publisher.publishPendingEvents() }.isInstanceOf(InstanceDied::class.java)
        val second = store(SECOND, storedAt.plusSeconds(1))
        survivor.publisher.publishPendingEvents()
        survivor.staleRecovery.handleStaleEvents()

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "B"))
        assertThat(state(first)).isEqualTo(RowState("RETRYING", 0, false))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        letStaleThresholdPass(first)
        survivor.staleRecovery.handleStaleEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(SECOND, TOPIC, KEY, "B"),
            Delivered(FIRST, TOPIC, KEY, "B")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 선점한_인스턴스가_Kafka_커밋_뒤_완료_표시_전에_죽으면_앞_행이_같은_키의_뒤_행_다음에_한_번_더_나간다() {
        val first = store(FIRST, storedAt)
        val dying = instance("A")
        dying.kafka.afterCommit = { throw InstanceDied() }
        val survivor = instance("B")

        assertThatThrownBy { dying.publisher.publishPendingEvents() }.isInstanceOf(InstanceDied::class.java)
        val second = store(SECOND, storedAt.plusSeconds(1))
        survivor.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(FIRST, TOPIC, KEY, "A"),
            Delivered(SECOND, TOPIC, KEY, "B")
        )
        assertThat(state(first)).isEqualTo(RowState("RETRYING", 0, false))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        letStaleThresholdPass(first)
        survivor.staleRecovery.handleStaleEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(FIRST, TOPIC, KEY, "A"),
            Delivered(SECOND, TOPIC, KEY, "B"),
            Delivered(FIRST, TOPIC, KEY, "B")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 브로커_실패_뒤_되돌리기가_DB_오류로_실패하면_앞_행이_선점된_채_남아_뒤에_저장된_같은_키의_행이_먼저_나가_순서가_뒤집힌다() {
        val first = store(FIRST, storedAt)
        val clock = MutableClock(Instant.now())
        val instance = instance("A", repository = repositoryFailingRelease(), backoffClock = clock)
        instance.kafka.beforeSend = { throw TimeoutException("Timeout expired after 60000ms while awaiting InitProducerId") }

        assertThatThrownBy { instance.publisher.publishPendingEvents() }
            .isInstanceOf(CannotAcquireLockException::class.java)
        assertThat(instance.publisher.isBrokerBackingOff()).isTrue()
        val second = store(SECOND, storedAt.plusSeconds(1))
        instance.kafka.beforeSend = {}
        clock.advanceMillis(BACKOFF_LONG_ENOUGH_MS)
        instance.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "A"))
        assertThat(state(first)).isEqualTo(RowState("RETRYING", 0, false))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        letStaleThresholdPass(first)
        instance.staleRecovery.handleStaleEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(SECOND, TOPIC, KEY, "A"),
            Delivered(FIRST, TOPIC, KEY, "A")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 앞_행이_재시도를_다_써서_멈추면_붙잡아_두던_같은_키의_뒤_행이_나가고_앞_행은_다시_넣어도_뒤늦게_나가_순서가_뒤집힌다() {
        val first = store(FIRST, storedAt)
        val second = store(SECOND, storedAt.plusSeconds(1))
        val instance = instance("A")
        instance.kafka.rejectSend = { row -> if (row == FIRST) RecordTooLargeException("record too large") else null }

        (1..3).forEach { round ->
            instance.publisher.publishPendingEvents()

            assertThat(readCommitted()).isEmpty()
            assertThat(state(first).retryCount).isEqualTo(round)
            assertThat(state(second)).isEqualTo(RowState("PENDING", 0, false))
        }
        assertThat(state(first)).isEqualTo(RowState("FAILED", 3, true))

        instance.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "A"))
        assertThat(state(first)).isEqualTo(RowState("FAILED", 3, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        instance.kafka.rejectSend = { null }
        TransactionTemplate(transactionManager).executeWithoutResult {
            OutboxEventService(outboxEventRepository, Mockito.mock(OutboxEventWriter::class.java)).requeueParked(listOf(first))
        }

        assertThat(state(first)).isEqualTo(RowState("PENDING", 0, false))

        instance.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(SECOND, TOPIC, KEY, "A"),
            Delivered(FIRST, TOPIC, KEY, "A")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 두_인스턴스가_같은_키의_행을_나눠_선점하면_뒤_행이_먼저_나가_순서가_뒤집힌다() {
        val first = store(FIRST, storedAt)
        val a = instance("A")
        val b = instance("B")

        val second = whileRoundIsPausedBeforeSend(a) {
            assertThat(state(first)).isEqualTo(RowState("RETRYING", 0, false))
            val second = store(SECOND, storedAt.plusSeconds(1))
            b.publisher.publishPendingEvents()

            assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "B"))
            assertThat(state(first)).isEqualTo(RowState("RETRYING", 0, false))
            assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
            second
        }

        assertThat(readCommitted()).containsExactly(
            Delivered(SECOND, TOPIC, KEY, "B"),
            Delivered(FIRST, TOPIC, KEY, "A")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    @Test
    fun 두_인스턴스가_나눠_선점한_뒤_앞_행의_전송이_실패하면_뒤_행만_나간_채_앞_행이_되돌아가_나중에_나간다() {
        val first = store(FIRST, storedAt)
        val a = instance("A")
        a.kafka.rejectSend = { TimeoutException("Expiring 1 record(s) for payment-0:120000 ms has passed since batch creation") }
        val b = instance("B")

        val second = whileRoundIsPausedBeforeSend(a) {
            val second = store(SECOND, storedAt.plusSeconds(1))
            b.publisher.publishPendingEvents()

            assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "B"))
            assertThat(state(first)).isEqualTo(RowState("RETRYING", 0, false))
            second
        }

        assertThat(readCommitted()).containsExactly(Delivered(SECOND, TOPIC, KEY, "B"))
        assertThat(state(first)).isEqualTo(RowState("PENDING", 0, false))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))

        b.publisher.publishPendingEvents()

        assertThat(readCommitted()).containsExactly(
            Delivered(SECOND, TOPIC, KEY, "B"),
            Delivered(FIRST, TOPIC, KEY, "B")
        )
        assertThat(state(first)).isEqualTo(RowState("PUBLISHED", 0, true))
        assertThat(state(second)).isEqualTo(RowState("PUBLISHED", 0, true))
    }

    private fun <T> whileRoundIsPausedBeforeSend(instance: Instance, duringPause: () -> T): T {
        val paused = CountDownLatch(1)
        val resume = CountDownLatch(1)
        instance.kafka.beforeSend = {
            paused.countDown()
            check(resume.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val round = pool.submit { instance.publisher.publishPendingEvents() }
            check(paused.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val result = duringPause()
            resume.countDown()
            round.get(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return result
        } finally {
            resume.countDown()
            pool.shutdown()
            pool.awaitTermination(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun store(
        row: String,
        createdAt: LocalDateTime,
        eventType: String = KNOWN_TYPE,
        eventData: String = payment(row)
    ): Long =
        outboxEventRepository.save(
            OutboxEvent(
                aggregateType = "Payment",
                aggregateId = "1",
                eventType = eventType,
                eventData = eventData,
                topic = TOPIC,
                partitionKey = KEY,
                createdAt = createdAt,
                updatedAt = createdAt
            )
        ).id!!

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

    private data class RowState(val status: String, val retryCount: Int, val processed: Boolean)

    private fun state(id: Long): RowState =
        jdbcTemplate.queryForObject(
            "SELECT status, retry_count, processed FROM outbox_events WHERE id = ?",
            RowMapper { rs, _ -> RowState(rs.getString("status"), rs.getInt("retry_count"), rs.getBoolean("processed")) },
            id
        )!!

    private fun nextAttemptAt(id: Long): LocalDateTime? =
        jdbcTemplate.queryForObject(
            "SELECT next_attempt_at FROM outbox_events WHERE id = ?",
            RowMapper { rs, _ -> rs.getTimestamp("next_attempt_at")?.toLocalDateTime() },
            id
        )

    private fun letStaleThresholdPass(id: Long) {
        jdbcTemplate.update(
            "UPDATE outbox_events SET updated_at = ? WHERE id = ?",
            Timestamp.valueOf(LocalDateTime.now().minus(Duration.ofMillis(STALE_THRESHOLD_MS + 60_000))),
            id
        )
    }

    private class Instance(
        val publisher: OutboxEventPublisher,
        val kafka: FakeKafka,
        val staleRecovery: OutboxMaintenanceScheduler
    )

    private fun instance(
        name: String,
        converter: AvroEventConverter = AvroEventConverter(objectMapper),
        repository: OutboxEventRepository = outboxEventRepository,
        backoffClock: Clock = Clock.systemUTC(),
        claimClock: Clock = Clock.systemDefaultZone()
    ): Instance {
        val kafka = FakeKafka(name)
        val claimer = OutboxEventClaimer(repository, transactionManager, claimClock)
        val backoff = OutboxBrokerBackoff(Mockito.mock(OutboxMetrics::class.java), clock = backoffClock)
        val recorder = OutboxPublishResultRecorder(repository, Mockito.mock(OutboxMetrics::class.java)).also {
            ReflectionTestUtils.setField(it, "conversionRetryWaitMs", CONVERSION_RETRY_WAIT_MS)
        }
        val publisher = OutboxEventPublisher(
            repository,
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
        val staleRecovery = OutboxMaintenanceScheduler(repository, publisher, transactionManager).also {
            ReflectionTestUtils.setField(it, "staleThresholdMs", STALE_THRESHOLD_MS)
        }
        return Instance(publisher, kafka, staleRecovery)
    }

    private fun converterThatAlsoKnows(eventType: String): AvroEventConverter {
        val current = AvroEventConverter(objectMapper)
        val converter = Mockito.mock(AvroEventConverter::class.java)
        whenever(converter.convertJsonToAvro(any(), any())).thenAnswer { invocation ->
            val type = invocation.arguments[0] as String
            current.convertJsonToAvro(if (type == eventType) KNOWN_TYPE else type, invocation.arguments[1] as String)
        }
        return converter
    }

    private fun repositoryFailingRelease(): OutboxEventRepository {
        val repository = Mockito.mock(
            OutboxEventRepository::class.java,
            AdditionalAnswers.delegatesTo<OutboxEventRepository>(outboxEventRepository)
        )
        doThrow(CannotAcquireLockException("Lock wait timeout exceeded; try restarting transaction"))
            .whenever(repository).releaseClaimedEvents(any(), any(), any(), any(), any())
        return repository
    }

    private data class Delivered(val row: String, val topic: String, val key: String, val sentBy: String)

    private class Appended(val record: Delivered) {
        @Volatile
        var committed = false
    }

    private fun readCommitted(): List<Delivered> = partitionLog.filter { it.committed }.map { it.record }

    private inner class FakeKafka(private val instance: String) {
        var beforeSend: () -> Unit = {}
        var rejectSend: (String) -> Exception? = { null }
        var afterCommit: () -> Unit = {}
        private val openTransaction = mutableListOf<Appended>()

        @Suppress("UNCHECKED_CAST")
        val template: KafkaTemplate<String, Any> = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, Any>

        init {
            whenever(template.send(any<String>(), any<String>(), any())).thenAnswer { invocation ->
                val topic = invocation.arguments[0] as String
                val key = invocation.arguments[1] as String
                val record = invocation.arguments[2] as GenericRecord
                val row = record.get("transactionId").toString()
                val rejection = rejectSend(row)
                if (rejection != null) {
                    CompletableFuture.failedFuture<SendResult<String, Any>>(rejection)
                } else {
                    val appended = Appended(Delivered(row, topic, key, instance))
                    partitionLog.add(appended)
                    openTransaction.add(appended)
                    CompletableFuture.completedFuture(
                        SendResult<String, Any>(
                            ProducerRecord(topic, key, record),
                            RecordMetadata(TopicPartition(topic, 0), 0L, 0, System.currentTimeMillis(), 0, 0)
                        )
                    )
                }
            }
            whenever(template.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>()))
                .thenAnswer { invocation ->
                    openTransaction.clear()
                    beforeSend()
                    @Suppress("UNCHECKED_CAST")
                    val result = (invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>)
                        .doInOperations(template)
                    openTransaction.forEach { it.committed = true }
                    afterCommit()
                    result
                }
        }
    }

    private class InstanceDied : Error("instance died before recording the outcome of its claim")

    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.systemDefault()
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
        fun advanceMillis(millis: Long) {
            now = now.plusMillis(millis)
        }
    }

    @Configuration
    @EntityScan(basePackageClasses = [OutboxEvent::class])
    @EnableJpaRepositories(basePackageClasses = [OutboxEventRepository::class])
    class TestConfig

    companion object {
        private const val TOPIC = "payment"
        private const val KEY = "order-10"
        private const val FIRST = "first"
        private const val SECOND = "second"
        private const val KNOWN_TYPE = "PaymentCompleted"
        private const val TYPE_ONLY_NEW_VERSION_KNOWS = "ShipmentDelayed"
        private const val PAYMENT_WITHOUT_TRANSACTION_ID =
            """{"paymentId":1,"orderId":10,"userId":100,"amount":"10000","method":"CREDIT_CARD","status":"SUCCESS","completedAt":"2026-12-25T10:00:00"}"""
        private const val STALE_THRESHOLD_MS = 600_000L
        private const val CONVERSION_RETRY_WAIT_MS = 60_000L
        private const val BACKOFF_LONG_ENOUGH_MS = 60_000L
        private const val LATCH_TIMEOUT_SECONDS = 30L

        @JvmStatic
        @DynamicPropertySource
        fun mysqlProperties(registry: DynamicPropertyRegistry) {
            MySqlContainerSupport.register(registry, "outbox_per_key_order_test")
        }
    }
}
