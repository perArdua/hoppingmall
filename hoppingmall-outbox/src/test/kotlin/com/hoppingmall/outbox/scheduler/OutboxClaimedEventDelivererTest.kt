package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.scheduler.OutboxClaimedEventDeliverer.PublishOutcome
import com.hoppingmall.outbox.scheduler.OutboxKafkaSender.SendAttempt
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.TimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.kafka.support.SendResult
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

@DisplayName("OutboxClaimedEventDeliverer")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxClaimedEventDelivererTest {

    @Mock
    private lateinit var outboxMetrics: OutboxMetrics

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    @Mock
    private lateinit var resultRecorder: OutboxPublishResultRecorder

    @Mock
    private lateinit var claimer: OutboxEventClaimer

    @Mock
    private lateinit var kafkaSender: OutboxKafkaSender

    @Mock
    private lateinit var sendResult: SendResult<String, Any>

    private lateinit var backoff: OutboxBrokerBackoff

    private lateinit var deliverer: OutboxClaimedEventDeliverer

    private val clock = MutableClock(START)
    private val claimedAt: LocalDateTime = LocalDateTime.ofInstant(START, ZoneOffset.UTC)
    private val steps = mutableListOf<String>()
    private val attempts = ArrayDeque<(List<Pair<OutboxEvent, Any>>) -> SendAttempt>()
    private var openTransactions = 0

    @BeforeEach
    fun setUp() {
        backoff = OutboxBrokerBackoff(outboxMetrics, 1_000, 30_000, clock)
        deliverer = OutboxClaimedEventDeliverer(transactionManager, backoff, resultRecorder, claimer, kafkaSender)
        Mockito.lenient().`when`(transactionManager.getTransaction(any())).thenAnswer {
            openTransactions++
            SimpleTransactionStatus()
        }
        Mockito.lenient().`when`(transactionManager.commit(any())).thenAnswer {
            openTransactions--
            null
        }
        Mockito.lenient().`when`(kafkaSender.send(any(), eq(claimedAt), any())).thenAnswer {
            val prepared = it.getArgument<List<Pair<OutboxEvent, Any>>>(0)
            record("${it.getArgument<String>(2)} 전송", prepared.map { (event, _) -> event.id })
            attempts.removeFirst()(prepared)
        }
        Mockito.lenient().`when`(claimer.releaseClaims(any(), eq(claimedAt))).thenAnswer {
            record("되돌리기", it.getArgument<List<OutboxEvent>>(0).map { event -> event.id })
        }
        Mockito.lenient().`when`(resultRecorder.markClaimedPublished(any(), eq(claimedAt))).thenAnswer {
            record("완료 표시", it.getArgument<List<Pair<OutboxEvent, SendResult<String, Any>>>>(0).map { (event, _) -> event.id })
        }
        Mockito.lenient().`when`(resultRecorder.recordFailure(any(), any(), eq(claimedAt))).thenAnswer {
            record("실패 기록", listOf(it.getArgument<OutboxEvent>(0).id))
        }
    }

    @Test
    fun 묶음이_나가면_DB_트랜잭션_안에서_완료를_표시하고_백오프를_처음으로_돌린다() {
        backoff.recordFailure()
        attempts.add(sent)

        val outcome = deliverer.publishClaimed(prepared(event(1L), event(2L)), claimedAt)

        assertThat(outcome).isEqualTo(PublishOutcome.PUBLISHED)
        assertThat(steps).containsExactly("batch 전송 [1, 2] 트랜잭션 0", "완료 표시 [1, 2] 트랜잭션 1")
        assertThat(backoff.isBackingOff()).isFalse()
    }

    @Test
    fun 보낼_행이_없으면_아무것도_하지_않고_나간_것으로_본다() {
        assertThat(deliverer.publishClaimed(emptyList(), claimedAt)).isEqualTo(PublishOutcome.PUBLISHED)
        assertThat(deliverer.publishPrepared(emptyList(), claimedAt, "stale")).isEqualTo(PublishOutcome.PUBLISHED)

        assertThat(steps).isEmpty()
    }

    @Test
    fun 보내지_않았으면_되돌리고_커밋_여부를_모르면_선점한_채로_둔다() {
        attempts.add { SendAttempt.Unsent }
        attempts.add { SendAttempt.Unconfirmed }

        val unsent = deliverer.publishPrepared(prepared(event(1L)), claimedAt, "stale")
        val unconfirmed = deliverer.publishPrepared(prepared(event(2L)), claimedAt, "stale")

        assertThat(listOf(unsent, unconfirmed)).containsOnly(PublishOutcome.LEFT_CLAIMED)
        assertThat(steps).containsExactly(
            "stale 전송 [1] 트랜잭션 0", "되돌리기 [1] 트랜잭션 0", "stale 전송 [2] 트랜잭션 0"
        )
        assertThat(backoff.isBackingOff()).isFalse()
    }

    @Test
    fun 브로커_쪽으로_실패하면_되돌린_뒤_백오프를_걸고_이유를_WARN으로_남긴다() {
        attempts.add(brokerFailure)
        whenever(claimer.releaseClaims(any(), eq(claimedAt))).thenAnswer {
            steps.add("되돌리기, 백오프 ${backoff.isBackingOff()}")
        }

        val (outcome, logs) = capturing { deliverer.publishClaimed(prepared(event(1L), event(2L)), claimedAt) }

        assertThat(outcome).isEqualTo(PublishOutcome.BROKER_FAILED)
        assertThat(steps).containsExactly("batch 전송 [1, 2] 트랜잭션 0", "되돌리기, 백오프 false")
        assertThat(backoff.isBackingOff()).isTrue()
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.WARN)
        assertThat(logs[0].loggerName).isEqualTo(PUBLISHER_LOGGER_NAME)
        assertThat(logs[0].formattedMessage).matches(
            "Outbox publishing paused for \\d+ms after a broker-side failure; " +
                "events go back to PENDING without using a retry: broker down"
        )
    }

    @Test
    fun 한_건이_메시지_쪽으로_실패하면_DB_트랜잭션_안에서_실패를_기록한다() {
        attempts.add(messageFailure)

        val outcome = deliverer.publishPrepared(prepared(event(1L)), claimedAt, "stale")

        assertThat(outcome).isEqualTo(PublishOutcome.MESSAGE_FAILED)
        assertThat(steps).containsExactly("stale 전송 [1] 트랜잭션 0", "실패 기록 [1] 트랜잭션 1")
        assertThat(backoff.isBackingOff()).isFalse()
    }

    @Test
    fun 묶음이_메시지_쪽으로_거부되면_한_건씩_보내고_같은_키의_뒤_행은_마지막에_되돌린다() {
        attempts.addAll(listOf(messageFailure, messageFailure, sent))

        val (outcome, logs) = capturing {
            deliverer.publishClaimed(prepared(event(1L, "a"), event(2L, "b"), event(3L, "a")), claimedAt)
        }

        assertThat(outcome).isEqualTo(PublishOutcome.MESSAGE_FAILED)
        assertThat(steps).containsExactly(
            "batch 전송 [1, 2, 3] 트랜잭션 0",
            "batch 전송 [1] 트랜잭션 0", "실패 기록 [1] 트랜잭션 1",
            "batch 전송 [2] 트랜잭션 0", "완료 표시 [2] 트랜잭션 1",
            "되돌리기 [3] 트랜잭션 0"
        )
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "Outbox batch of 3 events was rejected for a message-side reason; " +
                "publishing them one by one so only the rejected events use a retry",
            Level.INFO to "Outbox held back 1 events that share a key with a failed event to keep per-key order: ids=[3]"
        )
    }

    @Test
    fun 묶음이_거부됐어도_한_건씩_모두_나가면_나간_것으로_본다() {
        attempts.addAll(listOf(messageFailure, sent, sent))

        val outcome = deliverer.publishClaimed(prepared(event(1L, "a"), event(2L, "a")), claimedAt)

        assertThat(outcome).isEqualTo(PublishOutcome.PUBLISHED)
        assertThat(steps).containsExactly(
            "batch 전송 [1, 2] 트랜잭션 0",
            "batch 전송 [1] 트랜잭션 0", "완료 표시 [1] 트랜잭션 1",
            "batch 전송 [2] 트랜잭션 0", "완료 표시 [2] 트랜잭션 1"
        )
    }

    @Test
    fun 실패를_처리하기_전에_한도를_넘겼으면_실패를_기록하지_않고_되돌리며_한도를_WARN으로_남긴다() {
        attempts.add(messageFailure)
        whenever(claimer.claimExpired(claimedAt)).thenReturn(true)
        whenever(claimer.maxClaimAgeMs()).thenReturn(1_000)

        val (outcome, logs) = capturing { deliverer.publishPrepared(prepared(event(1L)), claimedAt, "stale") }

        assertThat(outcome).isEqualTo(PublishOutcome.LEFT_CLAIMED)
        assertThat(steps).containsExactly("stale 전송 [1] 트랜잭션 0", "되돌리기 [1] 트랜잭션 0")
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "Outbox stale claim expired before failure handling (limit 1000ms); " +
                "released 1 events to PENDING without using a retry: ids=[1]"
        )
    }

    @Test
    fun 브로커_실패가_세_번_이어지면_머리를_혼자_보내고_나머지가_나가면_머리와_같은_키를_되돌린다() {
        enterIsolation()
        attempts.addAll(listOf(brokerFailure, sent))

        val outcome = deliverer.publishClaimed(prepared(event(1L, "a"), event(2L, "b"), event(3L, "a")), claimedAt)

        assertThat(outcome).isEqualTo(PublishOutcome.MESSAGE_FAILED)
        assertThat(steps).containsExactly(
            "batch 전송 [1] 트랜잭션 0",
            "batch 전송 [2] 트랜잭션 0", "완료 표시 [2] 트랜잭션 1",
            "되돌리기 [1] 트랜잭션 0", "되돌리기 [3] 트랜잭션 0"
        )
    }

    @Test
    fun 머리가_두_격리_회차에_이어서_혼자_실패하면_DB_트랜잭션_안에서_실패를_기록한다() {
        repeat(2) {
            enterIsolation()
            attempts.addAll(listOf(brokerFailure, sent))
            steps.clear()

            deliverer.publishClaimed(prepared(event(1L, "a"), event(2L, "b")), claimedAt)
        }

        assertThat(steps).containsExactly(
            "batch 전송 [1] 트랜잭션 0",
            "batch 전송 [2] 트랜잭션 0", "완료 표시 [2] 트랜잭션 1",
            "실패 기록 [1] 트랜잭션 1"
        )
    }

    @Test
    fun 백오프가_5분_넘게_이어지면_첫_행_id를_ERROR로_남긴다() {
        backoff.recordFailure()
        clock.advanceMillis(300_001)
        attempts.add(brokerFailure)

        val (_, logs) = capturing { deliverer.publishClaimed(prepared(event(7L), event(8L)), claimedAt) }

        assertThat(logs.filter { it.level == Level.ERROR }.map { it.formattedMessage }).containsExactly(
            "Outbox publishing has been backing off for 300001ms after 2 consecutive broker-side failures; " +
                "first claimed event id=7: broker down"
        )
    }

    private val sent: (List<Pair<OutboxEvent, Any>>) -> SendAttempt =
        { prepared -> SendAttempt.Sent(prepared.map { (event, _) -> event to sendResult }) }

    private val messageFailure: (List<Pair<OutboxEvent, Any>>) -> SendAttempt =
        { SendAttempt.Failed(RecordTooLargeException("too large"), OutboxFailureClassifier.Side.MESSAGE) }

    private val brokerFailure: (List<Pair<OutboxEvent, Any>>) -> SendAttempt =
        { SendAttempt.Failed(TimeoutException("broker down"), OutboxFailureClassifier.Side.BROKER) }

    private fun record(step: String, ids: List<Long?>) {
        steps.add("$step $ids 트랜잭션 $openTransactions")
    }

    private fun enterIsolation() {
        repeat(3) { backoff.recordFailure() }
    }

    private fun prepared(vararg events: OutboxEvent): List<Pair<OutboxEvent, Any>> = events.map { it to "record-${it.id}" }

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

    private fun capturing(action: () -> PublishOutcome): Pair<PublishOutcome, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger(PUBLISHER_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val outcome = try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return outcome to appender.list.toList()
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
        private const val PUBLISHER_LOGGER_NAME = "com.hoppingmall.outbox.scheduler.OutboxEventPublisher"
        private val START: Instant = Instant.parse("2026-12-24T03:00:00Z")
    }
}
