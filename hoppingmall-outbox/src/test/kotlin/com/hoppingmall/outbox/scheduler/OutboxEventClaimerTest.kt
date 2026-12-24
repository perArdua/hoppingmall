package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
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
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

@DisplayName("OutboxEventClaimer")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxEventClaimerTest {

    @Mock
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    private val transactionStatus = SimpleTransactionStatus()
    private val clock = MutableClock(START)
    private val claimedAt: LocalDateTime = LocalDateTime.ofInstant(START, ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(transactionManager.getTransaction(any())).thenReturn(transactionStatus)
    }

    private fun claimer(maxClaimAgeMs: Long? = null): OutboxEventClaimer =
        OutboxEventClaimer(outboxEventRepository, transactionManager, clock).also { claimer ->
            maxClaimAgeMs?.let { ReflectionTestUtils.setField(claimer, "maxClaimAgeMs", it) }
        }

    @Test
    fun 잠금_조회로_받은_행을_READ_COMMITTED_트랜잭션_하나에서_마이크로초로_자른_시각으로_선점한다() {
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L, 2L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(2)

        var claim: OutboxEventClaimer.ClaimedBatch? = null
        val logs = captureLogs { claim = claimer().claimLockedBatch() }

        assertThat(claim).isEqualTo(OutboxEventClaimer.ClaimedBatch(listOf(1L, 2L), claimedAt))

        val definition = argumentCaptor<TransactionDefinition>()
        val order = inOrder(transactionManager, outboxEventRepository)
        order.verify(transactionManager).getTransaction(definition.capture())
        order.verify(outboxEventRepository).lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())
        order.verify(outboxEventRepository).claimEventsForPublish(
            ids = listOf(1L, 2L),
            nextStatus = "RETRYING",
            updatedAt = claimedAt,
            pendingStatus = "PENDING",
            failedStatus = "FAILED",
            maxRetries = 3
        )
        order.verify(transactionManager).commit(transactionStatus)
        order.verifyNoMoreInteractions()
        verify(transactionManager, times(1)).getTransaction(any())
        verify(transactionManager, times(1)).commit(any())
        assertThat(definition.firstValue.isolationLevel).isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED)
        assertThat(definition.firstValue.propagationBehavior).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED)
        assertThat(logs).isEmpty()
    }

    @Test
    fun 잠근_행이_없으면_선점_UPDATE_없이_빈_선점을_돌려준다() {
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(emptyList())

        val claim = claimer().claimLockedBatch()

        assertThat(claim.ids).isEmpty()
        assertThat(claim.claimedAt).isEqualTo(LocalDateTime.MIN)
        verify(outboxEventRepository, never()).claimEventsForPublish(any(), any(), any(), any(), any(), any())
        verify(transactionManager).commit(transactionStatus)
    }

    @Test
    fun 잠금_조회에_시계의_지금_시각을_마이크로초로_잘라_넘긴다() {
        whenever(outboxEventRepository.lockUnprocessedEventIds(any(), any(), any(), any(), any())).thenReturn(emptyList())

        claimer().claimLockedBatch()

        verify(outboxEventRepository).lockUnprocessedEventIds(
            status = "PENDING",
            retryStatus = "FAILED",
            maxRetries = 3,
            limit = 100,
            now = claimedAt
        )
    }

    @Test
    fun 선점_UPDATE가_잠근_행_수와_다르게_바꾸면_발행기의_로거_이름으로_경고를_남기고_잠근_행을_그대로_돌려준다() {
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L, 2L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(1)

        var claim: OutboxEventClaimer.ClaimedBatch? = null
        val logs = captureLogs { claim = claimer().claimLockedBatch() }

        assertThat(claim).isEqualTo(OutboxEventClaimer.ClaimedBatch(listOf(1L, 2L), claimedAt))
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.WARN)
        assertThat(logs[0].loggerName).isEqualTo(PUBLISHER_LOGGER_NAME)
        assertThat(logs[0].formattedMessage).isEqualTo("Outbox batch claim updated 1 rows for 2 locked ids")
    }

    @Test
    fun 선점_해제는_기본_격리_수준의_트랜잭션_하나에서_선점_시각_조건으로_PENDING으로_되돌린다() {
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        clock.advanceMillis(1_000)

        val logs = captureLogs { claimer().releaseClaims(listOf(event(1L), event(2L)), claimedAt) }

        val definition = argumentCaptor<TransactionDefinition>()
        val order = inOrder(transactionManager, outboxEventRepository)
        order.verify(transactionManager).getTransaction(definition.capture())
        order.verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(1L, 2L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        order.verify(transactionManager).commit(transactionStatus)
        order.verifyNoMoreInteractions()
        verify(transactionManager, times(1)).getTransaction(any())
        verify(transactionManager, times(1)).commit(any())
        assertThat(definition.firstValue.isolationLevel).isEqualTo(TransactionDefinition.ISOLATION_DEFAULT)
        assertThat(definition.firstValue.propagationBehavior).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED)
        assertThat(logs).isEmpty()
    }

    @Test
    fun 되돌릴_행이_없으면_트랜잭션을_열지_않는다() {
        claimer().releaseClaims(emptyList(), claimedAt)

        verifyNoInteractions(transactionManager, outboxEventRepository)
    }

    @Test
    fun 되돌린_행이_요청보다_적으면_다시_선점된_것을_경고로_남긴다() {
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        clock.advanceMillis(1_000)

        val logs = captureLogs { claimer().releaseClaims(listOf(event(1L), event(2L)), claimedAt) }

        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.WARN)
        assertThat(logs[0].loggerName).isEqualTo(PUBLISHER_LOGGER_NAME)
        assertThat(logs[0].formattedMessage).isEqualTo(
            "Outbox released 1 of 2 claimed events to PENDING; " +
                "the rest were re-claimed after claim at $claimedAt: ids=[1, 2]"
        )
    }

    @Test
    fun 선점_뒤_경과가_한도와_같으면_만료가_아니고_한도를_넘으면_만료다() {
        val claimer = claimer(maxClaimAgeMs = 1_000)

        clock.advanceMillis(1_000)
        assertThat(claimer.claimExpired(claimedAt)).isFalse()
        assertThatCode { claimer.ensureClaimFresh(claimedAt) }.doesNotThrowAnyException()

        clock.advanceMillis(1)
        assertThat(claimer.claimExpired(claimedAt)).isTrue()
        assertThatThrownBy { claimer.ensureClaimFresh(claimedAt) }
            .isInstanceOfSatisfying(OutboxEventClaimer.ClaimExpiredException::class.java) {
                assertThat(it.ageMs).isEqualTo(1_001L)
            }
            .hasMessage("Outbox claim expired after 1001ms")
        verifyNoInteractions(transactionManager, outboxEventRepository)
    }

    @Test
    fun 선점_한도의_기본값은_300000이고_선점_시각은_주입한_시계를_마이크로초로_자른_값이다() {
        val claimer = claimer()

        assertThat(claimer.maxClaimAgeMs()).isEqualTo(300_000L)
        assertThat(claimer.claimTimestamp()).isEqualTo(claimedAt)
        assertThat(LocalDateTime.ofInstant(START, ZoneOffset.UTC)).isNotEqualTo(claimedAt)
    }

    private fun event(id: Long): OutboxEvent {
        val event = OutboxEvent(
            aggregateType = "Payment",
            aggregateId = "1",
            eventType = "PaymentCompleted",
            eventData = """{"paymentId":1}""",
            topic = "payment",
            partitionKey = "1",
            status = OutboxStatus.RETRYING
        )
        ReflectionTestUtils.setField(event, "id", id)
        return event
    }

    private fun captureLogs(action: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PUBLISHER_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.toList()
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
        private val START: Instant = Instant.parse("2026-12-24T03:00:00.123456789Z")
    }
}
