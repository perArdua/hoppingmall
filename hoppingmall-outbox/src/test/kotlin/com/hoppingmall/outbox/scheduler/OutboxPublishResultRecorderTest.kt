package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.kafka.support.SendResult
import org.springframework.test.util.ReflectionTestUtils
import java.time.LocalDateTime

@DisplayName("OutboxPublishResultRecorder")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxPublishResultRecorderTest {

    @Mock
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Mock
    private lateinit var outboxMetrics: OutboxMetrics

    private val claimedAt: LocalDateTime = LocalDateTime.of(2026, 12, 24, 3, 0, 0, 123_456_000)

    private fun recorder() = OutboxPublishResultRecorder(outboxEventRepository, outboxMetrics)

    @Test
    fun 발행된_이벤트를_선점_시각_조건으로_한_번에_완료_표시하고_이벤트마다_발행_지표와_지연_지표를_기록한다() {
        val first = createOutboxEvent(id = 1L, createdAt = claimedAt.minusSeconds(2))
        val second = createOutboxEvent(id = 2L, createdAt = claimedAt.minusSeconds(1))
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(2)

        val logs = captureLogs {
            recorder().markClaimedPublished(listOf(first to sendResult(), second to sendResult()), claimedAt)
        }

        val processedAt = argumentCaptor<LocalDateTime>()
        val updatedAt = argumentCaptor<LocalDateTime>()
        verify(outboxEventRepository).markClaimedEventsProcessed(
            ids = eq(listOf(1L, 2L)),
            publishedStatus = eq("PUBLISHED"),
            processedAt = processedAt.capture(),
            updatedAt = updatedAt.capture(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(claimedAt)
        )
        assertThat(processedAt.firstValue).isEqualTo(updatedAt.firstValue)
        verify(outboxMetrics, times(2)).recordOutboxPublished("payment")
        verify(outboxMetrics).recordPublishLatency(first.createdAt)
        verify(outboxMetrics).recordPublishLatency(second.createdAt)
        assertThat(logs.filter { it.level.isGreaterOrEqual(Level.WARN) }).isEmpty()
        assertThat(logs.map { it.formattedMessage }).containsExactly(
            "Outbox event published successfully: eventId=1, topic=payment, offset=5",
            "Outbox event published successfully: eventId=2, topic=payment, offset=5"
        )
    }

    @Test
    fun 완료_표시된_행이_발행한_행보다_적으면_발행기의_로거_이름으로_경고를_남기고_지표는_발행한_만큼_기록한다() {
        val first = createOutboxEvent(id = 1L)
        val second = createOutboxEvent(id = 2L)
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureLogs {
            recorder().markClaimedPublished(listOf(first to sendResult(), second to sendResult()), claimedAt)
        }

        val warnings = logs.filter { it.level == Level.WARN }
        assertThat(warnings).hasSize(1)
        assertThat(warnings[0].loggerName).isEqualTo(PUBLISHER_LOGGER_NAME)
        assertThat(warnings[0].formattedMessage).isEqualTo(
            "Outbox completion marked 1 of 2 published events; " +
                "the rest were re-claimed after claim at $claimedAt: ids=[1, 2]"
        )
        verify(outboxMetrics, times(2)).recordOutboxPublished("payment")
        verify(outboxMetrics, times(2)).recordPublishLatency(any())
    }

    @Test
    fun 실패한_이벤트는_재시도_횟수를_올려_선점_시각_조건으로_FAILED를_표시하고_실패_지표를_한_번_기록한다() {
        val event = createOutboxEvent(id = 7L)
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)

        val logs = captureLogs { recorder().recordFailure(event, RuntimeException("boom"), claimedAt) }

        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(7L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("boom"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = isNull(),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxMetrics).recordOutboxFailed("payment")
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.WARN)
        assertThat(logs[0].formattedMessage).isEqualTo("Outbox event failed, will retry: eventId=7, retryCount=1, error=boom")
    }

    @Test
    fun 재시도를_다_쓴_이벤트는_처리가_끝난_FAILED로_표시하고_수동으로_다시_넣으라는_오류를_남긴다() {
        val event = createOutboxEvent(id = 7L, retryCount = OutboxPublishResultRecorder.MAX_RETRIES - 1)
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)

        val logs = captureLogs { recorder().recordFailure(event, RuntimeException("boom"), claimedAt) }

        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(7L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Max retries exceeded: boom"),
            retryCount = eq(3),
            processed = eq(true),
            processedAt = eq(event.processedAt),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        assertThat(event.processedAt).isNotNull()
        verify(outboxMetrics).recordOutboxFailed("payment")
        assertThat(logs).hasSize(1)
        assertThat(logs[0].level).isEqualTo(Level.ERROR)
        assertThat(logs[0].loggerName).isEqualTo(PUBLISHER_LOGGER_NAME)
        assertThat(logs[0].formattedMessage).isEqualTo(
            "Outbox event parked after max retries for a message-side failure and excluded from publishing; " +
                "requeue it manually once fixed: eventId=7, error=boom"
        )
    }

    @Test
    fun 실패_표시가_한_행도_바꾸지_못하면_다시_선점된_것을_경고로_남긴다() {
        val event = createOutboxEvent(id = 7L)
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(0)

        val logs = captureLogs { recorder().recordFailure(event, RuntimeException("boom"), claimedAt) }

        assertThat(logs.map { it.formattedMessage }).containsExactly(
            "Outbox event failed, will retry: eventId=7, retryCount=1, error=boom",
            "Outbox event 7 was re-claimed after claim at $claimedAt; skipped failure mark"
        )
        assertThat(logs).allMatch { it.level == Level.WARN }
        verify(outboxMetrics).recordOutboxFailed("payment")
    }

    @Test
    fun 예외에_메시지가_없으면_Unknown_error로_표시한다() {
        val event = createOutboxEvent(id = 7L)
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)

        recorder().recordFailure(event, RuntimeException(), claimedAt)

        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(7L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Unknown error"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = isNull(),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
    }

    @Test
    fun ID가_없는_이벤트의_실패는_표시하지도_지표로_기록하지도_않는다() {
        val event = createOutboxEvent(id = null)

        val logs = captureLogs { recorder().recordFailure(event, RuntimeException("boom"), claimedAt) }

        verifyNoInteractions(outboxEventRepository, outboxMetrics)
        assertThat(event.status).isEqualTo(OutboxStatus.RETRYING)
        assertThat(event.retryCount).isZero()
        assertThat(logs).isEmpty()
    }

    private fun createOutboxEvent(
        id: Long?,
        retryCount: Int = 0,
        createdAt: LocalDateTime = LocalDateTime.now()
    ): OutboxEvent {
        val event = OutboxEvent(
            aggregateType = "Payment",
            aggregateId = "1",
            eventType = "PaymentCompleted",
            eventData = """{"paymentId":1}""",
            topic = "payment",
            partitionKey = "1",
            status = OutboxStatus.RETRYING,
            createdAt = createdAt
        )
        if (id != null) {
            ReflectionTestUtils.setField(event, "id", id)
        }
        if (retryCount > 0) {
            ReflectionTestUtils.setField(event, "retryCount", retryCount)
        }
        return event
    }

    private fun sendResult(): SendResult<String, Any> =
        SendResult(
            ProducerRecord<String, Any>("payment", "1", "record"),
            RecordMetadata(TopicPartition("payment", 0), 5L, 0, System.currentTimeMillis(), 0, 0)
        )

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

    companion object {
        private const val PUBLISHER_LOGGER_NAME = "com.hoppingmall.outbox.scheduler.OutboxEventPublisher"
    }
}
