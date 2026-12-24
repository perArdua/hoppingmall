package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import com.hoppingmall.outbox.service.OutboxEventService
import com.hoppingmall.outbox.service.OutboxEventWriter
import com.hoppingmall.outbox.support.MySqlContainerSupport
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.RecordTooLargeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@DisplayName("변환에 실패한 아웃박스 행의 다음 시도까지 기다림")
@DisplayNameGeneration(ReplaceUnderscores::class)
@DataJpaTest(showSql = false, properties = ["spring.jpa.hibernate.ddl-auto=create-drop"])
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
    private val clock = MutableClock(Instant.now())
    private val otherClaimAt: LocalDateTime = LocalDateTime.now().plusHours(1).truncatedTo(ChronoUnit.MICROS)

    @AfterEach
    fun tearDown() {
        jdbcTemplate.update("DELETE FROM outbox_events")
    }

    @Test
    fun 모르는_타입의_행은_재시도를_쓰지_않고_미뤄지고_기다리는_동안에는_다시_선점되지_않는다() {
        insert(Seed("unknown", UNKNOWN_TYPE, payment("unknown")))
        val instance = instance()
        val firstClaimAt = now()

        val afterEachRound = (1..3).map {
            instance.publisher.publishPendingEvents()
            row("unknown")
        }
        clock.advance(WAIT.minusMillis(1))
        instance.publisher.publishPendingEvents()
        val justBeforeDue = row("unknown")
        clock.advance(Duration.ofMillis(1))
        instance.publisher.publishPendingEvents()
        val afterSecondAttempt = row("unknown")

        assertDeferred(afterEachRound[0], nextAttemptAt = firstClaimAt.plus(WAIT), deferrals = 1)
        assertThat(afterEachRound[1]).isEqualTo(afterEachRound[0])
        assertThat(afterEachRound[2]).isEqualTo(afterEachRound[0])
        assertThat(justBeforeDue).isEqualTo(afterEachRound[0])
        assertDeferred(afterSecondAttempt, nextAttemptAt = firstClaimAt.plus(WAIT).plus(WAIT), deferrals = 2)
        assertThat(instance.deferredCount()).isEqualTo(2.0)
        assertThat(instance.failedCount()).isZero()
        assertThat(instance.failedCountOfTopic("payment")).isZero()
        assertThat(instance.gauges()).isEqualTo(
            mapOf("outbox.event.pending.count" to 1.0, "outbox.event.failed.current" to 0.0, "outbox.parked" to 0.0)
        )
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    fun 모르는_타입의_행은_정한_횟수만큼_미뤄진_뒤_다음에_선점됐을_때_발행_대상에서_빠지고_다시_선점되지_않는다() {
        insert(Seed("unknown", UNKNOWN_TYPE, payment("unknown")))
        val instance = instance()

        repeat(MAX_DEFERRALS) {
            instance.publisher.publishPendingEvents()
            clock.advance(WAIT)
        }
        val afterLastDeferral = row("unknown")
        val dueAt = now()
        val gaugesBeforeParking = instance.gauges()
        instance.publisher.publishPendingEvents()
        val parked = row("unknown")
        clock.advance(WAIT)
        instance.publisher.publishPendingEvents()
        val afterAnotherRound = row("unknown")
        jdbcTemplate.update(
            "UPDATE outbox_events SET updated_at = ? WHERE partition_key = 'unknown'",
            Timestamp.valueOf(LocalDateTime.now().minusMinutes(11))
        )
        OutboxMaintenanceScheduler(outboxEventRepository, instance.publisher, transactionManager).handleStaleEvents()

        assertDeferred(afterLastDeferral, nextAttemptAt = dueAt, deferrals = MAX_DEFERRALS)
        assertParkedAfterDeferrals(parked, deferrals = MAX_DEFERRALS)
        assertThat(afterAnotherRound).isEqualTo(parked)
        assertThat(row("unknown").minus("updated_at")).isEqualTo(parked.minus("updated_at"))
        assertThat(instance.deferredCount()).isEqualTo(MAX_DEFERRALS.toDouble())
        assertThat(instance.failedCount()).isEqualTo(1.0)
        assertThat(instance.failedCountOfTopic("payment")).isEqualTo(1.0)
        assertThat(gaugesBeforeParking).isEqualTo(
            mapOf("outbox.event.pending.count" to 1.0, "outbox.event.failed.current" to 0.0, "outbox.parked" to 0.0)
        )
        assertThat(instance.gauges()).isEqualTo(
            mapOf("outbox.event.pending.count" to 0.0, "outbox.event.failed.current" to 1.0, "outbox.parked" to 1.0)
        )
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    fun 다시_넣은_행은_미룬_횟수가_0으로_돌아가_정한_횟수만큼_다시_미뤄질_수_있다() {
        insertWaiting(
            Seed("parked", UNKNOWN_TYPE, payment("parked"), status = "FAILED"),
            updatedAt = LocalDateTime.now().minusMinutes(1),
            nextAttemptAt = null,
            processed = true,
            deferralCount = MAX_DEFERRALS
        )
        val parkedId = jdbcTemplate.queryForObject(
            "SELECT id FROM outbox_events WHERE partition_key = 'parked'", Long::class.java
        )!!
        val service = OutboxEventService(outboxEventRepository, Mockito.mock(OutboxEventWriter::class.java))
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()
        val beforeRequeue = row("parked")
        TransactionTemplate(transactionManager).execute { service.requeueParked(listOf(parkedId)) }
        val requeued = row("parked")
        instance.publisher.publishPendingEvents()

        assertThat(beforeRequeue["processed"]).isEqualTo(true)
        assertThat(requeued["status"]).isEqualTo("PENDING")
        assertThat(requeued["deferral_count"]).isEqualTo(0)
        assertDeferred(row("parked"), nextAttemptAt = claimAt.plus(WAIT), deferrals = 1)
        assertThat(instance.failedCount()).isZero()
    }

    @Test
    fun 필수_필드가_빠진_행은_재시도를_쓰고_다음_시도까지_기다려_세_번째_실패에_발행_대상에서_빠진다() {
        insert(Seed("broken", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID))
        val instance = instance()
        val firstClaimAt = now()

        instance.publisher.publishPendingEvents()
        val afterFirst = row("broken")
        instance.publisher.publishPendingEvents()
        val whileWaiting = row("broken")
        val gaugesWhileWaiting = instance.gauges()
        clock.advance(WAIT)
        instance.publisher.publishPendingEvents()
        val afterSecond = row("broken")
        instance.publisher.publishPendingEvents()
        val whileWaitingAgain = row("broken")
        clock.advance(WAIT)
        instance.publisher.publishPendingEvents()
        val afterThird = row("broken")
        clock.advance(WAIT)
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(
            afterFirst, retryCount = 1, error = MISSING_FIELD_ERROR, nextAttemptAt = firstClaimAt.plus(WAIT)
        )
        assertThat(whileWaiting).isEqualTo(afterFirst)
        assertFailedWithRetriesLeft(
            afterSecond, retryCount = 2, error = MISSING_FIELD_ERROR, nextAttemptAt = firstClaimAt.plus(WAIT).plus(WAIT)
        )
        assertThat(whileWaitingAgain).isEqualTo(afterSecond)
        assertParked(afterThird, error = MISSING_FIELD_ERROR)
        assertThat(row("broken")).isEqualTo(afterThird)
        assertThat(instance.failedCount()).isEqualTo(3.0)
        assertThat(instance.failedCountOfTopic("payment")).isEqualTo(3.0)
        assertThat(instance.deferredCount()).isZero()
        assertThat(gaugesWhileWaiting).isEqualTo(
            mapOf("outbox.event.pending.count" to 0.0, "outbox.event.failed.current" to 1.0, "outbox.parked" to 0.0)
        )
        assertThat(instance.gauges()).isEqualTo(
            mapOf("outbox.event.pending.count" to 0.0, "outbox.event.failed.current" to 1.0, "outbox.parked" to 1.0)
        )
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    @Timeout(30)
    fun 한_묶음을_채운_행이_모두_미뤄지면_한_번의_실행은_그_행들을_한_번씩만_선점하고_끝난다() {
        insert((1..BATCH).map { Seed("unknown$it", UNKNOWN_TYPE, payment("unknown$it")) })
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()

        assertThat(count("processed = true")).isZero()
        assertThat(count("status = 'PENDING' AND retry_count = 0")).isEqualTo(BATCH.toLong())
        assertThat(instance.deferredCount()).isEqualTo(BATCH.toDouble())
        assertThat(instance.failedCount()).isZero()
        assertThat(instance.kafka.transactions.get()).isZero()
        assertThat(count("next_attempt_at = ? AND deferral_count = 1", Timestamp.valueOf(claimAt.plus(WAIT))))
            .isEqualTo(BATCH.toLong())
    }

    @Test
    @Timeout(60)
    fun 한_묶음을_채운_행이_모두_변환에_실패하면_한_번의_실행은_재시도를_한_번씩만_쓰고_끝난다() {
        insert((1..BATCH).map { Seed("broken$it", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID) })
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()

        assertThat(count("processed = true")).isZero()
        assertThat(count("status = 'FAILED' AND retry_count = 1 AND next_attempt_at = ?", Timestamp.valueOf(claimAt.plus(WAIT))))
            .isEqualTo(BATCH.toLong())
        assertThat(instance.failedCount()).isEqualTo(BATCH.toDouble())
        assertThat(instance.deferredCount()).isZero()
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    @Timeout(60)
    fun 모르는_타입의_행이_많이_쌓여_있어도_한_번의_실행이_묶음마다_UPDATE_하나로_미루고_그_뒤의_행을_발행한다() {
        val batches = 20
        insert(
            (1..batches * BATCH).map { Seed("unknown$it", UNKNOWN_TYPE, payment("unknown$it")) } +
                (1..3).map { Seed("ok$it", KNOWN_TYPE, payment("ok$it")) }
        )
        val instance = instance()
        startStatementHistory()

        instance.publisher.publishPendingEvents()

        assertThat(instance.kafka.sentKeys).containsExactly("ok1", "ok2", "ok3")
        assertThat(count("status = 'PENDING' AND deferral_count = 1")).isEqualTo(batches * BATCH.toLong())
        assertThat(instance.deferredCount()).isEqualTo(batches * BATCH.toDouble())
        assertThat(statements("%deferral_count = deferral_count + 1%")).hasSize(batches)
    }

    @Test
    @Timeout(30)
    fun 한_묶음에_변환되는_행과_미뤄지는_행이_섞여_있으면_변환된_행만_나가고_미뤄진_행은_같은_실행에서_다시_선점되지_않는다() {
        insert(
            (1..2 * BATCH).map {
                if (it <= BATCH && it % 2 == 1) {
                    Seed("unknown$it", UNKNOWN_TYPE, payment("unknown$it"))
                } else {
                    Seed("ok$it", KNOWN_TYPE, payment("ok$it"))
                }
            }
        )
        val instance = instance()

        instance.publisher.publishPendingEvents()

        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(BATCH + BATCH / 2L)
        assertThat(count("processed = false AND status = 'PENDING' AND retry_count = 0")).isEqualTo(BATCH / 2L)
        assertThat(instance.kafka.sendsPerTransaction).containsExactly(BATCH / 2, BATCH)
        assertThat(instance.kafka.sentKeys).allMatch { it.startsWith("ok") }
        assertThat(instance.deferredCount()).isEqualTo(BATCH / 2.0)
        assertThat(instance.failedCount()).isZero()
    }

    @Test
    fun 변환에_실패한_행_뒤에_꽉_찬_묶음이_두_번_이어질_만큼_밀려_있어도_그_행은_한_번의_실행에서_재시도를_한_번만_쓴다() {
        val behind = 2 * (BATCH - 1)
        insert(
            listOf(Seed("broken", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID)) +
                (1..behind).map { Seed("ok$it", KNOWN_TYPE, payment("ok$it")) }
        )
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(
            row("broken"), retryCount = 1, error = MISSING_FIELD_ERROR, nextAttemptAt = claimAt.plus(WAIT)
        )
        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(behind.toLong())
        assertThat(instance.kafka.sentKeys).hasSize(behind).doesNotContain("broken")
        assertThat(instance.kafka.sendsPerTransaction).containsExactly(BATCH - 1, BATCH - 1)
        assertThat(instance.failedCount()).isEqualTo(1.0)
    }

    @Test
    fun 변환에_실패한_행_뒤에_꽉_찬_묶음이_한_번만_나올_만큼_밀려_있어도_그_행은_재시도를_한_번만_쓰고_다음_실행에서도_기다린다() {
        insert(
            listOf(Seed("broken", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID)) +
                (1 until BATCH).map { Seed("ok$it", KNOWN_TYPE, payment("ok$it")) }
        )
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()
        val afterFirstRun = row("broken")
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(
            afterFirstRun, retryCount = 1, error = MISSING_FIELD_ERROR, nextAttemptAt = claimAt.plus(WAIT)
        )
        assertThat(row("broken")).isEqualTo(afterFirstRun)
        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(BATCH - 1L)
        assertThat(instance.kafka.transactions.get()).isEqualTo(1)
    }

    @Test
    fun 타입을_모르는_인스턴스가_세_번을_선점해도_행은_발행_대상에_남고_타입을_아는_인스턴스가_선점하면_발행된다() {
        insert(Seed("first", UNKNOWN_TYPE, payment("first")))
        val unaware = instance()
        val askedOfAware = mutableListOf<String>()
        val aware = instance(converterThatAlsoKnows(UNKNOWN_TYPE, askedOfAware))

        repeat(3) {
            unaware.publisher.publishPendingEvents()
            clock.advance(WAIT)
        }
        val afterThreeClaims = row("first")
        aware.publisher.publishPendingEvents()

        assertDeferred(afterThreeClaims, nextAttemptAt = now(), deferrals = 3)
        val published = row("first")
        assertThat(published["status"]).isEqualTo("PUBLISHED")
        assertThat(published["processed"]).isEqualTo(true)
        assertThat(published["retry_count"]).isEqualTo(0)
        assertThat(askedOfAware).containsExactly(payment("first"))
        assertThat(aware.kafka.sentKeys).containsExactly("first")
        assertThat(unaware.deferredCount()).isEqualTo(3.0)
        assertThat(unaware.failedCount()).isZero()
        assertThat(unaware.kafka.transactions.get()).isZero()
    }

    @Test
    fun 타입을_모르는_인스턴스만_정한_횟수를_넘겨_선점하면_타입을_아는_인스턴스가_있어도_행이_발행_대상에서_빠진다() {
        insert(Seed("first", UNKNOWN_TYPE, payment("first")))
        val unaware = instance()
        val askedOfAware = mutableListOf<String>()
        val aware = instance(converterThatAlsoKnows(UNKNOWN_TYPE, askedOfAware))

        repeat(MAX_DEFERRALS + 1) {
            unaware.publisher.publishPendingEvents()
            clock.advance(WAIT)
        }
        val parked = row("first")
        aware.publisher.publishPendingEvents()

        assertParkedAfterDeferrals(parked, deferrals = MAX_DEFERRALS)
        assertThat(row("first")).isEqualTo(parked)
        assertThat(askedOfAware).isEmpty()
        assertThat(aware.kafka.transactions.get()).isZero()
        assertThat(unaware.deferredCount()).isEqualTo(MAX_DEFERRALS.toDouble())
        assertThat(unaware.failedCount()).isEqualTo(1.0)
    }

    @Test
    fun 타입을_모르는_인스턴스가_미룬_행은_타입을_아는_인스턴스도_기다린_뒤에야_선점해_발행한다() {
        insert(Seed("first", UNKNOWN_TYPE, payment("first")))
        val unaware = instance()
        val askedOfAware = mutableListOf<String>()
        val aware = instance(converterThatAlsoKnows(UNKNOWN_TYPE, askedOfAware))
        val claimAt = now()

        unaware.publisher.publishPendingEvents()
        val deferred = row("first")
        aware.publisher.publishPendingEvents()
        val whileWaiting = row("first")
        val askedWhileWaiting = askedOfAware.toList()
        clock.advance(WAIT)
        aware.publisher.publishPendingEvents()

        assertDeferred(deferred, nextAttemptAt = claimAt.plus(WAIT), deferrals = 1)
        assertThat(whileWaiting).isEqualTo(deferred)
        assertThat(askedWhileWaiting).isEmpty()
        val published = row("first")
        assertThat(published["status"]).isEqualTo("PUBLISHED")
        assertThat(published["processed"]).isEqualTo(true)
        assertThat(published["retry_count"]).isEqualTo(0)
        assertThat(aware.kafka.sentKeys).containsExactly("first")
        assertThat(unaware.deferredCount()).isEqualTo(1.0)
        assertThat(unaware.failedCount()).isZero()
        assertThat(aware.failedCount()).isZero()
    }

    @Test
    fun 오래된_선점_복구가_다시_보내려던_행도_모르는_타입이면_재시도를_쓰지_않고_미뤄져_이어지는_회차에_선점되지_않는다() {
        insertStaleClaim(Seed("stale", UNKNOWN_TYPE, payment("stale")))
        val instance = instance()
        val claimAt = now()

        OutboxMaintenanceScheduler(outboxEventRepository, instance.publisher, transactionManager).handleStaleEvents()
        val afterRecovery = row("stale")
        instance.publisher.publishPendingEvents()
        instance.publisher.publishPendingEvents()

        assertDeferred(afterRecovery, nextAttemptAt = claimAt.plus(WAIT), deferrals = 1)
        assertThat(row("stale")).isEqualTo(afterRecovery)
        assertThat(instance.deferredCount()).isEqualTo(1.0)
        assertThat(instance.failedCount()).isZero()
        assertThat(instance.kafka.transactions.get()).isZero()
    }

    @Test
    fun 오래된_선점_복구가_다시_보내려던_행의_필수_필드가_빠졌으면_재시도를_쓰고_다음_시도까지_기다린다() {
        insertStaleClaim(Seed("stale", KNOWN_TYPE, PAYMENT_WITHOUT_TRANSACTION_ID))
        val instance = instance()
        val claimAt = now()

        OutboxMaintenanceScheduler(outboxEventRepository, instance.publisher, transactionManager).handleStaleEvents()
        val afterRecovery = row("stale")
        instance.publisher.publishPendingEvents()

        assertFailedWithRetriesLeft(
            afterRecovery, retryCount = 1, error = MISSING_FIELD_ERROR, nextAttemptAt = claimAt.plus(WAIT)
        )
        assertThat(row("stale")).isEqualTo(afterRecovery)
        assertThat(instance.failedCount()).isEqualTo(1.0)
        assertThat(instance.deferredCount()).isZero()
    }

    @Test
    fun 기다리는_시간이_stale_기준보다_길어_복구가_먼저_집어도_모르는_타입의_행은_재시도를_쓰지_않고_다시_미뤄진다() {
        insertWaiting(
            Seed("waiting", UNKNOWN_TYPE, payment("waiting")),
            updatedAt = LocalDateTime.now().minusMinutes(11),
            nextAttemptAt = now().plusMinutes(30)
        )
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()
        val afterPublisherRound = row("waiting")
        OutboxMaintenanceScheduler(outboxEventRepository, instance.publisher, transactionManager).handleStaleEvents()

        assertThat(afterPublisherRound["status"]).isEqualTo("PENDING")
        assertThat(time(afterPublisherRound["next_attempt_at"])).isEqualTo(claimAt.plusMinutes(30))
        assertDeferred(row("waiting"), nextAttemptAt = claimAt.plus(WAIT), deferrals = 1)
        assertThat(instance.deferredCount()).isEqualTo(1.0)
        assertThat(instance.failedCount()).isZero()
    }

    @Test
    fun 다음_시도_시각이_없는_행은_FAILED여도_전과_같이_기다림_없이_선점되어_발행된다() {
        insert(
            Seed("pending", KNOWN_TYPE, payment("pending")),
            Seed("failedOnce", KNOWN_TYPE, payment("failedOnce"), status = "FAILED", retryCount = 1),
            Seed("failedTwice", KNOWN_TYPE, payment("failedTwice"), status = "FAILED", retryCount = 2)
        )
        val instance = instance()

        instance.publisher.publishPendingEvents()

        assertThat(instance.kafka.sentKeys).containsExactly("pending", "failedOnce", "failedTwice")
        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(3L)
        assertThat(count("next_attempt_at IS NOT NULL")).isZero()
        assertThat(count("deferral_count <> 0")).isZero()
    }

    @Test
    fun 기다리는_행이_앞에_쌓여_있어도_선점은_그_뒤의_행으로_묶음을_채운다() {
        val notYet = now().plus(WAIT)
        val waiting = BATCH + 20
        val claimable = BATCH + 50
        inOneTransaction {
            (1..waiting).forEach {
                insertWaiting(
                    Seed("waiting$it", KNOWN_TYPE, payment("waiting$it"), status = if (it % 2 == 0) "FAILED" else "PENDING"),
                    updatedAt = LocalDateTime.now().minusMinutes(2),
                    nextAttemptAt = notYet,
                    createdAt = LocalDateTime.now().minusMinutes(5).plusNanos(it * 1000L)
                )
            }
        }
        insert((1..claimable).map { Seed("ok$it", KNOWN_TYPE, payment("ok$it")) })
        val waitingBefore = waitingRows()
        val instance = instance()

        instance.publisher.publishPendingEvents()

        assertThat(instance.kafka.sendsPerTransaction).containsExactly(BATCH, claimable - BATCH)
        assertThat(instance.kafka.sentKeys).hasSize(claimable).allMatch { it.startsWith("ok") }
        assertThat(count("processed = true AND status = 'PUBLISHED'")).isEqualTo(claimable.toLong())
        assertThat(waitingRows()).hasSize(waiting).isEqualTo(waitingBefore)
    }

    @Test
    fun 기다리던_행은_다음_시도_시각이_되면_선점되고_그_전에는_선점되지_않는다() {
        insertWaiting(
            Seed("waiting", KNOWN_TYPE, payment("waiting"), status = "FAILED", retryCount = 1),
            updatedAt = LocalDateTime.now().minusSeconds(1),
            nextAttemptAt = now().plus(WAIT)
        )
        val instance = instance()

        clock.advance(WAIT.minus(Duration.ofNanos(1_000)))
        instance.publisher.publishPendingEvents()
        val sentBeforeDue = instance.kafka.sentKeys.toList()
        clock.advance(Duration.ofNanos(1_000))
        instance.publisher.publishPendingEvents()

        assertThat(sentBeforeDue).isEmpty()
        assertThat(instance.kafka.sentKeys).containsExactly("waiting")
        assertThat(row("waiting")["status"]).isEqualTo("PUBLISHED")
    }

    @Test
    fun 다시_넣기는_다음_시도_시각을_지워_다음_회차에_바로_나가게_한다() {
        insertWaiting(
            Seed("parked", KNOWN_TYPE, payment("parked"), status = "FAILED", retryCount = 3),
            updatedAt = LocalDateTime.now().minusMinutes(1),
            nextAttemptAt = now().plusMinutes(30),
            processed = true,
            deferralCount = 4
        )
        val parkedId = jdbcTemplate.queryForObject(
            "SELECT id FROM outbox_events WHERE partition_key = 'parked'", Long::class.java
        )!!
        val service = OutboxEventService(outboxEventRepository, Mockito.mock(OutboxEventWriter::class.java))
        val instance = instance()

        val requeued = TransactionTemplate(transactionManager).execute { service.requeueParked(listOf(parkedId)) }
        val requeuedRow = row("parked")
        instance.publisher.publishPendingEvents()

        assertThat(requeued).isEqualTo(1)
        assertThat(requeuedRow["status"]).isEqualTo("PENDING")
        assertThat(requeuedRow["retry_count"]).isEqualTo(0)
        assertThat(requeuedRow["processed"]).isEqualTo(false)
        assertThat(requeuedRow["next_attempt_at"]).isNull()
        assertThat(requeuedRow["deferral_count"]).isEqualTo(0)
        assertThat(instance.kafka.sentKeys).containsExactly("parked")
        assertThat(row("parked")["status"]).isEqualTo("PUBLISHED")
    }

    @Test
    fun 아는_타입인데_JSON이_깨진_행은_필수_필드가_빠진_행과_같이_재시도를_쓰고_다음_시도까지_기다린다() {
        insert(Seed("malformed", KNOWN_TYPE, """{"paymentId":"""))
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()
        val afterFirst = row("malformed")
        instance.publisher.publishPendingEvents()

        assertThat(afterFirst["status"]).isEqualTo("FAILED")
        assertThat(afterFirst["processed"]).isEqualTo(false)
        assertThat(afterFirst["retry_count"]).isEqualTo(1)
        assertThat(afterFirst["error_message"] as String).startsWith("Unexpected end-of-input")
        assertThat(time(afterFirst["next_attempt_at"])).isEqualTo(claimAt.plus(WAIT))
        assertThat(row("malformed")).isEqualTo(afterFirst)
        assertThat(instance.failedCount()).isEqualTo(1.0)
        assertThat(instance.deferredCount()).isZero()
    }

    @Test
    fun 모르는_타입이면_JSON이_깨져_있어도_재시도를_쓰지_않고_미룬다() {
        insert(Seed("unknown", UNKNOWN_TYPE, """{"paymentId":"""))
        val instance = instance()
        val claimAt = now()

        instance.publisher.publishPendingEvents()

        assertDeferred(row("unknown"), nextAttemptAt = claimAt.plus(WAIT), deferrals = 1)
        assertThat(instance.failedCount()).isZero()
    }

    @Test
    fun 미루기_직전에_다른_쪽이_다시_선점한_행은_미루지_않고_그대로_둔다() {
        insert((1..3).map { Seed("unknown$it", UNKNOWN_TYPE, payment("unknown$it")) })
        val instance = instance(converterThatReclaimsBeforeFailing("unknown2"))

        val warnings = captureWarnings { instance.publisher.publishPendingEvents() }

        assertThat(row("unknown1")["status"]).isEqualTo("PENDING")
        assertThat(row("unknown3")["deferral_count"]).isEqualTo(1)
        assertLeftToOtherClaim(row("unknown2"))
        assertThat(instance.deferredCount()).isEqualTo(2.0)
        assertThat(warnings).singleElement().asString()
            .contains("Outbox deferred 2 of 3 claimed events", "the rest were re-claimed after claim at")
    }

    @Test
    fun 끝내기_직전에_다른_쪽이_다시_선점한_행은_끝내지_않고_그대로_둔다() {
        (1..2).forEach {
            insertWaiting(
                Seed("unknown$it", UNKNOWN_TYPE, payment("unknown$it")),
                updatedAt = LocalDateTime.now().minusMinutes(2),
                nextAttemptAt = now(),
                deferralCount = MAX_DEFERRALS
            )
        }
        val instance = instance(converterThatReclaimsBeforeFailing("unknown2"))

        val problems = captureWarnings { instance.publisher.publishPendingEvents() }

        assertParkedAfterDeferrals(row("unknown1"), deferrals = MAX_DEFERRALS)
        assertLeftToOtherClaim(row("unknown2"), deferrals = MAX_DEFERRALS)
        assertThat(instance.failedCount()).isEqualTo(1.0)
        assertThat(problems).singleElement().asString()
            .contains("Outbox parked 1 of 2 claimed events", "the rest were re-claimed after claim at")
    }

    @Test
    fun 재시도를_다_쓰고도_처리_끝_표시가_없는_FAILED_행은_잠금_조회에서부터_빠진다() {
        insert(
            Seed("exhausted", KNOWN_TYPE, payment("exhausted"), status = "FAILED", retryCount = 3),
            Seed("pending", KNOWN_TYPE, payment("pending"))
        )
        val exhaustedBefore = row("exhausted")
        val instance = instance()

        val warnings = captureWarnings { instance.publisher.publishPendingEvents() }

        assertThat(instance.kafka.sentKeys).containsExactly("pending")
        assertThat(row("exhausted")).isEqualTo(exhaustedBefore)
        assertThat(warnings).isEmpty()
    }

    @Test
    fun 생성_순서와_ID_순서가_다르면_생성_순서대로_보낸다() {
        val base = LocalDateTime.now().minusMinutes(1)
        insert(
            Seed("createdLater", KNOWN_TYPE, payment("createdLater"), createdAt = base.plusSeconds(2)),
            Seed("createdEarlier", KNOWN_TYPE, payment("createdEarlier"), createdAt = base.plusSeconds(1))
        )
        val instance = instance()

        instance.publisher.publishPendingEvents()

        assertThat(instance.kafka.sentKeys).containsExactly("createdEarlier", "createdLater")
    }

    @RepeatedTest(2)
    @Timeout(60)
    fun 타입을_모르는_인스턴스와_아는_인스턴스가_동시에_돌아도_모르는_쪽이_선점한_행은_미뤄질_뿐이고_모든_행이_한_번씩_발행된다() {
        val rows = 2 * BATCH
        insert((1..rows).map { Seed("row$it", UNKNOWN_TYPE, payment("row$it")) })
        val unaware = instance()
        val aware = instance(converterThatAlsoKnows(UNKNOWN_TYPE, CopyOnWriteArrayList()))
        val pool = Executors.newFixedThreadPool(2)

        try {
            repeat(2) {
                val start = CountDownLatch(1)
                val runs = listOf(unaware, aware).map { instance ->
                    pool.submit {
                        start.await()
                        instance.publisher.publishPendingEvents()
                    }
                }
                start.countDown()
                runs.forEach { it.get(30, TimeUnit.SECONDS) }
                clock.advance(WAIT)
            }
        } finally {
            pool.shutdown()
        }
        aware.publisher.publishPendingEvents()

        assertThat(count("processed = true AND status = 'PUBLISHED' AND retry_count = 0")).isEqualTo(rows.toLong())
        assertThat(aware.kafka.sentKeys).hasSize(rows).doesNotHaveDuplicates()
        assertThat(unaware.kafka.transactions.get()).isZero()
        assertThat(unaware.failedCount()).isZero()
        assertThat(aware.failedCount()).isZero()
    }

    @Test
    fun 전송이_메시지_쪽으로_실패한_행은_전과_같이_기다림_없이_연달아_세_회차에_선점되어_발행_대상에서_빠진다() {
        insert(Seed("rejected", KNOWN_TYPE, payment("rejected")))
        val instance = instance(kafka = fakeKafka(failWith = RecordTooLargeException("record too large")))

        val afterEachRound = (1..3).map {
            instance.publisher.publishPendingEvents()
            row("rejected")
        }

        assertFailedWithRetriesLeft(afterEachRound[0], retryCount = 1, error = "record too large", nextAttemptAt = null)
        assertFailedWithRetriesLeft(afterEachRound[1], retryCount = 2, error = "record too large", nextAttemptAt = null)
        assertParked(afterEachRound[2], error = "record too large")
        assertThat(instance.failedCount()).isEqualTo(3.0)
        assertThat(instance.deferredCount()).isZero()
        assertThat(instance.kafka.transactions.get()).isEqualTo(3)
    }

    private fun assertDeferred(row: Map<String, Any?>, nextAttemptAt: LocalDateTime, deferrals: Int) {
        assertThat(row["status"]).isEqualTo("PENDING")
        assertThat(row["processed"]).isEqualTo(false)
        assertThat(row["processed_at"]).isNull()
        assertThat(row["retry_count"]).isEqualTo(0)
        assertThat(row["deferral_count"]).isEqualTo(deferrals)
        assertThat(row["error_message"]).isEqualTo(DEFERRED_ERROR)
        assertThat(time(row["next_attempt_at"])).isEqualTo(nextAttemptAt)
    }

    private fun assertParkedAfterDeferrals(row: Map<String, Any?>, deferrals: Int) {
        assertThat(row["status"]).isEqualTo("FAILED")
        assertThat(row["processed"]).isEqualTo(true)
        assertThat(row["processed_at"]).isNotNull()
        assertThat(row["retry_count"]).isEqualTo(0)
        assertThat(row["deferral_count"]).isEqualTo(deferrals)
        assertThat(row["error_message"]).isEqualTo(
            "Unknown event type: $UNKNOWN_TYPE; parked after $deferrals deferrals because " +
                "no instance that claimed it had a schema for it"
        )
        assertThat(row["next_attempt_at"]).isNull()
    }

    private fun assertLeftToOtherClaim(row: Map<String, Any?>, deferrals: Int = 0) {
        assertThat(row["status"]).isEqualTo("RETRYING")
        assertThat(row["processed"]).isEqualTo(false)
        assertThat(time(row["updated_at"])).isEqualTo(otherClaimAt)
        assertThat(row["deferral_count"]).isEqualTo(deferrals)
        assertThat(row["error_message"]).isNull()
    }

    private fun assertFailedWithRetriesLeft(
        row: Map<String, Any?>,
        retryCount: Int,
        error: String,
        nextAttemptAt: LocalDateTime?
    ) {
        assertThat(row["status"]).isEqualTo("FAILED")
        assertThat(row["processed"]).isEqualTo(false)
        assertThat(row["processed_at"]).isNull()
        assertThat(row["retry_count"]).isEqualTo(retryCount)
        assertThat(row["error_message"]).isEqualTo(error)
        assertThat(time(row["next_attempt_at"])).isEqualTo(nextAttemptAt)
    }

    private fun assertParked(row: Map<String, Any?>, error: String) {
        assertThat(row["status"]).isEqualTo("FAILED")
        assertThat(row["processed"]).isEqualTo(true)
        assertThat(row["processed_at"]).isNotNull()
        assertThat(row["retry_count"]).isEqualTo(3)
        assertThat(row["error_message"]).isEqualTo("Max retries exceeded: $error")
        assertThat(row["next_attempt_at"]).isNull()
    }

    private data class Seed(
        val key: String,
        val eventType: String,
        val eventData: String,
        val status: String = "PENDING",
        val retryCount: Int = 0,
        val createdAt: LocalDateTime? = null
    )

    private fun insert(vararg seeds: Seed) = insert(seeds.toList())

    private fun insert(seeds: List<Seed>) {
        val base = LocalDateTime.now().minusMinutes(1)
        inOneTransaction {
            jdbcTemplate.batchUpdate(
                "INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, event_data, topic, partition_key, " +
                    "status, retry_count, created_at, updated_at, processed) VALUES ('Payment', ?, ?, ?, 'payment', ?, " +
                    "?, ?, ?, ?, false)",
                seeds.mapIndexed { i, seed ->
                    val at = Timestamp.valueOf(seed.createdAt ?: base.plusNanos((i + 1) * 1000L))
                    arrayOf<Any>(seed.key, seed.eventType, seed.eventData, seed.key, seed.status, seed.retryCount, at, at)
                }
            )
        }
    }

    private fun inOneTransaction(action: () -> Unit) {
        TransactionTemplate(transactionManager).executeWithoutResult { action() }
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

    private fun insertWaiting(
        seed: Seed,
        updatedAt: LocalDateTime,
        nextAttemptAt: LocalDateTime?,
        createdAt: LocalDateTime = LocalDateTime.now().minusMinutes(30),
        processed: Boolean = false,
        deferralCount: Int = 0
    ) {
        jdbcTemplate.update(
            "INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, event_data, topic, partition_key, " +
                "status, retry_count, created_at, updated_at, processed, processed_at, next_attempt_at, deferral_count) " +
                "VALUES ('Payment', ?, ?, ?, 'payment', ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            seed.key,
            seed.eventType,
            seed.eventData,
            seed.key,
            seed.status,
            seed.retryCount,
            Timestamp.valueOf(createdAt),
            Timestamp.valueOf(updatedAt),
            processed,
            if (processed) Timestamp.valueOf(updatedAt) else null,
            nextAttemptAt?.let { Timestamp.valueOf(it) },
            deferralCount
        )
    }

    private fun startStatementHistory() {
        jdbcTemplate.update("TRUNCATE TABLE performance_schema.events_statements_history_long")
        jdbcTemplate.update(
            "UPDATE performance_schema.setup_consumers SET ENABLED = 'YES' WHERE NAME = 'events_statements_history_long'"
        )
    }

    private fun statements(pattern: String): List<String> =
        jdbcTemplate.queryForList(
            "SELECT SQL_TEXT FROM performance_schema.events_statements_history_long " +
                "WHERE CURRENT_SCHEMA = DATABASE() AND SQL_TEXT LIKE ? AND SQL_TEXT NOT LIKE '%performance_schema%' " +
                "ORDER BY EVENT_ID",
            String::class.java,
            pattern
        )

    private fun captureWarnings(action: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage }
    }

    private fun row(key: String): Map<String, Any?> =
        jdbcTemplate.queryForMap("SELECT * FROM outbox_events WHERE partition_key = ?", key)

    private fun waitingRows(): List<Map<String, Any?>> =
        jdbcTemplate.queryForList("SELECT * FROM outbox_events WHERE partition_key LIKE 'waiting%' ORDER BY id")

    private fun count(condition: String, vararg args: Any): Long =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE $condition", Long::class.java, *args)!!

    private fun time(value: Any?): LocalDateTime? = when (value) {
        null -> null
        is Timestamp -> value.toLocalDateTime()
        else -> value as LocalDateTime
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)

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

        fun deferredCount(): Double = registry.find("outbox.event.deferred.count").counter()?.count() ?: 0.0

        fun failedCountOfTopic(topic: String): Double =
            registry.find("outbox.event.failed.by_topic").tag("topic", topic).counter()?.count() ?: 0.0

        fun gauges(): Map<String, Double> =
            listOf("outbox.event.pending.count", "outbox.event.failed.current", "outbox.parked")
                .associateWith { registry.get(it).gauge().value() }
    }

    private fun instance(
        converter: AvroEventConverter = AvroEventConverter(objectMapper),
        kafka: FakeKafka = fakeKafka()
    ): Instance {
        val registry = SimpleMeterRegistry()
        val metrics = OutboxMetrics(registry, outboxEventRepository)
        val claimer = OutboxEventClaimer(outboxEventRepository, transactionManager, clock)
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

    private fun converterThatReclaimsBeforeFailing(key: String): AvroEventConverter {
        val current = AvroEventConverter(objectMapper)
        val converter = Mockito.mock(AvroEventConverter::class.java)
        whenever(converter.convertJsonToAvro(any(), any())).thenAnswer { invocation ->
            val data = invocation.arguments[1] as String
            if (data == payment(key)) {
                jdbcTemplate.update(
                    "UPDATE outbox_events SET status = 'RETRYING', updated_at = ? WHERE partition_key = ?",
                    Timestamp.valueOf(otherClaimAt),
                    key
                )
            }
            current.convertJsonToAvro(invocation.arguments[0] as String, data)
        }
        return converter
    }

    private class FakeKafka(
        val template: KafkaTemplate<String, Any>,
        val transactions: AtomicInteger,
        val sentKeys: MutableList<String>,
        val sendsPerTransaction: MutableList<Int>
    )

    @Suppress("UNCHECKED_CAST")
    private fun fakeKafka(failWith: RuntimeException? = null): FakeKafka {
        val template = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, Any>
        val transactions = AtomicInteger()
        val sentKeys = mutableListOf<String>()
        val sendsPerTransaction = mutableListOf<Int>()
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
                val sentBefore = sentKeys.size
                val result = (invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>)
                    .doInOperations(template)
                sendsPerTransaction.add(sentKeys.size - sentBefore)
                if (failWith != null) throw failWith
                result
            }
        return FakeKafka(template, transactions, sentKeys, sendsPerTransaction)
    }

    private class MutableClock(start: Instant) : Clock() {
        private val now = AtomicReference(start)
        override fun getZone(): ZoneId = ZoneId.systemDefault()
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now.get()
        fun advance(duration: Duration) {
            now.updateAndGet { it.plus(duration) }
        }
    }

    @Configuration
    @EntityScan(basePackageClasses = [OutboxEvent::class])
    @EnableJpaRepositories(basePackageClasses = [OutboxEventRepository::class])
    class TestConfig

    companion object {
        private const val BATCH = OutboxEventClaimer.BATCH_LIMIT
        private const val MAX_DEFERRALS = 10
        private val WAIT: Duration = Duration.ofMillis(60_000)
        private const val UNKNOWN_TYPE = "ShipmentDelayed"
        private const val DEFERRED_ERROR =
            "Unknown event type: ShipmentDelayed; deferred without using a retry because this instance has no schema for it"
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
