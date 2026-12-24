package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.repository.OutboxEventRepository
import com.hoppingmall.outbox.scheduler.OutboxKafkaSender.SendAttempt
import org.apache.kafka.clients.producer.Callback
import org.apache.kafka.clients.producer.MockProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.serialization.Serializer
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaOperations
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.core.ProducerFactory
import org.springframework.kafka.support.SendResult
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@DisplayName("OutboxKafkaSender")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxKafkaSenderTest {

    @Mock
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    @Mock
    private lateinit var kafkaTemplate: KafkaTemplate<String, Any>

    @Mock
    private lateinit var firstFuture: CompletableFuture<SendResult<String, Any>>

    @Mock
    private lateinit var secondFuture: CompletableFuture<SendResult<String, Any>>

    @Mock
    private lateinit var sendResult: SendResult<String, Any>

    private lateinit var claimer: OutboxEventClaimer

    private val clock = MutableClock(START)
    private val claimedAt: LocalDateTime = LocalDateTime.ofInstant(START, ZoneOffset.UTC)

    @BeforeEach
    fun setUp() {
        claimer = OutboxEventClaimer(outboxEventRepository, transactionManager, clock)
        ReflectionTestUtils.setField(claimer, "maxClaimAgeMs", MAX_CLAIM_AGE_MS)
    }

    @Test
    fun 받은_순서대로_Kafka_트랜잭션_하나로_보내고_커밋한_뒤_이벤트별_전송_결과를_돌려준다() {
        val producer = TestProducer()
        val first = event(1L, partitionKey = "a")
        val second = event(2L, partitionKey = "b")

        val (attempt, logs) = send(templateOf(producer), first to "record-1", second to "record-2")

        assertThat(attempt).isInstanceOf(SendAttempt.Sent::class.java)
        val results = (attempt as SendAttempt.Sent).results
        assertThat(results.map { it.first }).containsExactly(first, second)
        assertThat(results.map { it.second.producerRecord.value() }).containsExactly("record-1", "record-2")
        assertThat(producer.commitCount()).isEqualTo(1)
        assertThat(producer.transactionAborted()).isFalse()
        assertThat(producer.history().map { Triple(it.topic(), it.key(), it.value()) }).containsExactly(
            Triple("payment", "a", "record-1"),
            Triple("payment", "b", "record-2")
        )
        assertThat(logs).isEmpty()
    }

    @Test
    fun 파티션_키가_없는_이벤트는_빈_문자열_키로_보낸다() {
        val producer = TestProducer()

        send(templateOf(producer), event(1L, partitionKey = null) to "record-1")

        assertThat(producer.history().map { it.key() }).containsExactly("")
    }

    @Test
    fun 모든_행을_보낸_뒤에_전송_응답을_행마다_10초까지_기다린다() {
        whenever(firstFuture.get(10, TimeUnit.SECONDS)).thenReturn(sendResult)
        whenever(secondFuture.get(10, TimeUnit.SECONDS)).thenReturn(sendResult)
        whenever(kafkaTemplate.send("payment", "a", "record-1")).thenReturn(firstFuture)
        whenever(kafkaTemplate.send("payment", "b", "record-2")).thenReturn(secondFuture)
        runCallbackDirectly()

        send(kafkaTemplate, event(1L, partitionKey = "a") to "record-1", event(2L, partitionKey = "b") to "record-2")

        val order = inOrder(kafkaTemplate, firstFuture, secondFuture)
        order.verify(kafkaTemplate).send("payment", "a", "record-1")
        order.verify(kafkaTemplate).send("payment", "b", "record-2")
        order.verify(firstFuture).get(10, TimeUnit.SECONDS)
        order.verify(secondFuture).get(10, TimeUnit.SECONDS)
    }

    @Test
    fun 보내기_전에_한도를_넘겼으면_아무것도_보내지_않고_Kafka_트랜잭션을_버린다() {
        val producer = TestProducer()
        clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)

        val (attempt, logs) = send(templateOf(producer), event(1L) to "record-1", claimKind = "stale")

        assertThat(attempt).isSameAs(SendAttempt.Unsent)
        assertThat(producer.sendCalls).isZero()
        assertThat(producer.transactionAborted()).isTrue()
        assertThat(producer.commitCount()).isZero()
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.WARN)
        assertThat(logs[0].formattedMessage).isEqualTo(
            "Outbox stale claim expired after 1001ms (limit 1000ms); " +
                "aborted Kafka transaction and released 1 events to PENDING: ids=[1]"
        )
    }

    @Test
    fun 보낸_뒤_커밋_전에_한도를_넘기면_Kafka_트랜잭션을_버린다() {
        val producer = TestProducer { clock.advanceMillis(MAX_CLAIM_AGE_MS + 1) }

        val (attempt, _) = send(templateOf(producer), event(1L) to "record-1")

        assertThat(attempt).isSameAs(SendAttempt.Unsent)
        assertThat(producer.sendCalls).isEqualTo(1)
        assertThat(producer.transactionAborted()).isTrue()
        assertThat(producer.commitCount()).isZero()
        assertThat(producer.history()).isEmpty()
    }

    @Test
    fun 메시지_쪽_이유로_거부되면_Kafka_트랜잭션을_버리고_잡은_예외와_메시지_쪽_판정을_돌려준다() {
        val rejection = RecordTooLargeException("too large")
        val producer = TestProducer { throw rejection }

        val (attempt, logs) = send(templateOf(producer), event(1L) to "record-1", event(2L) to "record-2")

        assertThat(attempt).isInstanceOf(SendAttempt.Failed::class.java)
        val failed = attempt as SendAttempt.Failed
        assertThat(failed.side).isEqualTo(OutboxFailureClassifier.Side.MESSAGE)
        assertThat(failed.failure).isSameAs(rejection)
        assertThat(producer.transactionAborted()).isTrue()
        assertThat(producer.commitCount()).isZero()
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.ERROR)
        assertThat(logs[0].formattedMessage).isEqualTo("Outbox publish failed for 2 events: ids=[1, 2]")
    }

    @Test
    fun 응답을_기다리다_난_예외는_종류_그대로_담아_돌려준다() {
        val rejected = ExecutionException(RecordTooLargeException("too large"))
        val timedOut = TimeoutException("no ack")
        whenever(firstFuture.get(10, TimeUnit.SECONDS)).thenAnswer { throw rejected }
        whenever(secondFuture.get(10, TimeUnit.SECONDS)).thenAnswer { throw timedOut }
        whenever(kafkaTemplate.send("payment", "1", "record-1")).thenReturn(firstFuture, secondFuture)
        runCallbackDirectly()

        val rejectedAttempt = send(kafkaTemplate, event(1L) to "record-1").first as SendAttempt.Failed
        val timedOutAttempt = send(kafkaTemplate, event(1L) to "record-1").first as SendAttempt.Failed

        assertThat(rejectedAttempt.failure).isSameAs(rejected)
        assertThat(rejectedAttempt.side).isEqualTo(OutboxFailureClassifier.Side.MESSAGE)
        assertThat(timedOutAttempt.failure).isSameAs(timedOut)
        assertThat(timedOutAttempt.side).isEqualTo(OutboxFailureClassifier.Side.BROKER)
    }

    @Test
    fun 커밋이_실패하면_브로커_쪽_실패로_돌려준다() {
        val commitFailure = KafkaException("commit failed")
        val producer = TestProducer().apply { commitTransactionException = commitFailure }

        val (attempt, _) = send(templateOf(producer), event(1L) to "record-1")

        assertThat(attempt).isInstanceOf(SendAttempt.Failed::class.java)
        val failed = attempt as SendAttempt.Failed
        assertThat(failed.failure).isSameAs(commitFailure)
        assertThat(failed.side).isEqualTo(OutboxFailureClassifier.Side.BROKER)
    }

    @Test
    fun Kafka_트랜잭션이_결과_없이_끝나면_커밋_여부를_모르는_것으로_돌려준다() {
        val (attempt, logs) = send(kafkaTemplate, event(1L) to "record-1", event(2L) to "record-2")

        assertThat(attempt).isSameAs(SendAttempt.Unconfirmed)
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.ERROR)
        assertThat(logs[0].formattedMessage).isEqualTo(
            "Outbox Kafka transaction returned no result, so whether it committed is unknown; " +
                "left 2 events RETRYING for stale recovery: ids=[1, 2]"
        )
    }

    private fun send(
        template: KafkaTemplate<String, Any>,
        vararg prepared: Pair<OutboxEvent, Any>,
        claimKind: String = "batch"
    ): Pair<SendAttempt, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger(PUBLISHER_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val attempt = try {
            OutboxKafkaSender(template, claimer).send(prepared.toList(), claimedAt, claimKind)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return attempt to appender.list.toList()
    }

    private fun templateOf(producer: TestProducer): KafkaTemplate<String, Any> =
        KafkaTemplate(object : ProducerFactory<String, Any> {
            override fun createProducer(): Producer<String, Any> = producer
            override fun createProducer(txIdPrefix: String?): Producer<String, Any> = producer
            override fun transactionCapable(): Boolean = true
        })

    private fun runCallbackDirectly() {
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            (invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>).doInOperations(kafkaTemplate)
        }
    }

    private fun event(id: Long, partitionKey: String? = "1"): OutboxEvent {
        val event = OutboxEvent(
            aggregateType = "Payment",
            aggregateId = "1",
            eventType = "PaymentCompleted",
            eventData = """{"paymentId":1}""",
            topic = "payment",
            partitionKey = partitionKey,
            status = OutboxStatus.RETRYING
        )
        ReflectionTestUtils.setField(event, "id", id)
        return event
    }

    private class TestProducer(private val onSend: () -> Unit = {}) :
        MockProducer<String, Any>(true, StringSerializer(), Serializer<Any> { _, _ -> ByteArray(0) }) {

        var sendCalls = 0
            private set

        init {
            initTransactions()
        }

        override fun send(record: ProducerRecord<String, Any>, callback: Callback?): Future<RecordMetadata> {
            sendCalls++
            onSend()
            return super.send(record, callback)
        }
    }

    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
        fun advanceMillis(millis: Long) {
            now = now.plusMillis(millis)
        }
    }

    companion object {
        private const val MAX_CLAIM_AGE_MS = 1_000L
        private const val PUBLISHER_LOGGER_NAME = "com.hoppingmall.outbox.scheduler.OutboxEventPublisher"
        private val START: Instant = Instant.parse("2026-12-24T03:00:00Z")
    }
}
