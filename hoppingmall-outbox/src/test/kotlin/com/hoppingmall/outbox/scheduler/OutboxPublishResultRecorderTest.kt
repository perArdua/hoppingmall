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
import org.assertj.core.api.Assertions.assertThatThrownBy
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
import org.mockito.kotlin.never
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

    @Test
    fun 변환에_실패한_이벤트는_재시도_횟수를_올리고_선점_시각에서_기다리는_시간만큼_뒤를_다음_시도_시각으로_남긴다() {
        val event = createOutboxEvent(id = 7L)
        stubConversionFailureMark(1)

        val logs = captureLogs { recorder().recordConversionFailure(event, RuntimeException("boom"), claimedAt) }

        verify(outboxEventRepository).markClaimedEventConversionFailed(
            id = eq(7L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("boom"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = isNull(),
            nextAttemptAt = eq(claimedAt.plusSeconds(60)),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxMetrics).recordOutboxFailed("payment")
        verify(outboxMetrics, never()).recordOutboxDeferred(any())
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "Outbox event failed, will retry: eventId=7, retryCount=1, error=boom"
        )
    }

    @Test
    fun 변환_실패의_다음_시도_시각은_설정한_기다리는_시간을_따른다() {
        val event = createOutboxEvent(id = 7L)
        stubConversionFailureMark(1)
        val recorder = recorder().also { ReflectionTestUtils.setField(it, "conversionRetryWaitMs", 1_500L) }

        recorder.recordConversionFailure(event, RuntimeException("boom"), claimedAt)

        assertThat(conversionFailureNextAttemptAt()).isEqualTo(claimedAt.plusNanos(1_500_000_000))
    }

    @Test
    fun 변환_실패로_재시도를_다_쓴_이벤트는_다음_시도_시각_없이_처리가_끝난_FAILED로_표시한다() {
        val event = createOutboxEvent(id = 7L, retryCount = OutboxPublishResultRecorder.MAX_RETRIES - 1)
        stubConversionFailureMark(1)

        val logs = captureLogs { recorder().recordConversionFailure(event, RuntimeException("boom"), claimedAt) }

        verify(outboxEventRepository).markClaimedEventConversionFailed(
            id = eq(7L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Max retries exceeded: boom"),
            retryCount = eq(3),
            processed = eq(true),
            processedAt = eq(event.processedAt),
            nextAttemptAt = isNull(),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        assertThat(event.processedAt).isNotNull()
        verify(outboxMetrics).recordOutboxFailed("payment")
        assertThat(logs.map { it.level }).containsExactly(Level.ERROR)
    }

    @Test
    fun 변환_실패_표시가_한_행도_바꾸지_못하면_다시_선점된_것을_경고로_남긴다() {
        val event = createOutboxEvent(id = 7L)
        stubConversionFailureMark(0)

        val logs = captureLogs { recorder().recordConversionFailure(event, RuntimeException("boom"), claimedAt) }

        assertThat(logs.map { it.formattedMessage }).containsExactly(
            "Outbox event failed, will retry: eventId=7, retryCount=1, error=boom",
            "Outbox event 7 was re-claimed after claim at $claimedAt; skipped failure mark"
        )
        assertThat(logs).allMatch { it.level == Level.WARN }
    }

    @Test
    fun ID가_없는_이벤트의_변환_실패는_표시하지도_지표로_기록하지도_않는다() {
        val event = createOutboxEvent(id = null)

        recorder().recordConversionFailure(event, RuntimeException("boom"), claimedAt)

        verifyNoInteractions(outboxEventRepository, outboxMetrics)
        assertThat(event.retryCount).isZero()
    }

    @Test
    fun 모르는_타입의_이벤트들은_UPDATE_하나로_재시도_없이_PENDING으로_되돌리고_미룬_수만큼_미룸_지표를_올린다() {
        val events = listOf(unknownTypeEvent(7L, "ShipmentDelayed"), unknownTypeEvent(8L, "ShipmentLost", deferralCount = 9))
        whenever(outboxEventRepository.deferClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(2)

        val logs = captureLogs { recorder().deferOrParkUnknownTypes(events, claimedAt) }

        verify(outboxEventRepository).deferClaimedEvents(
            ids = eq(listOf(7L, 8L)),
            pendingStatus = eq("PENDING"),
            nextAttemptAt = eq(claimedAt.plusSeconds(60)),
            updatedAt = any(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository, never()).parkClaimedEvents(any(), any(), any(), any(), any(), any())
        verify(outboxMetrics).recordOutboxDeferred(2)
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        assertThat(logs.map { Triple(it.loggerName, it.level, it.formattedMessage) }).containsExactly(
            Triple(
                PUBLISHER_LOGGER_NAME,
                Level.WARN,
                "Outbox deferred 2 of 2 claimed events whose type this instance cannot convert, without using a retry; " +
                    "next attempt after 60000ms, parked after 10 deferrals: " +
                    "types={ShipmentDelayed=1, ShipmentLost=1}, ids=[7, 8]"
            )
        )
    }

    @Test
    fun 미루기가_일부_행만_바꾸면_바뀐_수만_지표에_올리고_나머지는_다시_선점됐다고_남긴다() {
        val events = listOf(unknownTypeEvent(7L, "ShipmentDelayed"), unknownTypeEvent(8L, "ShipmentDelayed"))
        whenever(outboxEventRepository.deferClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureLogs { recorder().deferOrParkUnknownTypes(events, claimedAt) }

        verify(outboxMetrics).recordOutboxDeferred(1)
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "Outbox deferred 1 of 2 claimed events whose type this instance cannot convert, " +
                "without using a retry; next attempt after 60000ms, parked after 10 deferrals: " +
                "types={ShipmentDelayed=2}, ids=[7, 8]; the rest were re-claimed after claim at $claimedAt"
        )
    }

    @Test
    fun 정한_횟수만큼_미뤄진_이벤트는_토픽마다_UPDATE_하나로_처리_끝인_FAILED로_바꾸고_실패_지표를_토픽별로_올린다() {
        val events = listOf(
            unknownTypeEvent(1L, "ShipmentDelayed", deferralCount = 10),
            unknownTypeEvent(2L, "ShipmentDelayed", deferralCount = 12),
            unknownTypeEvent(3L, "ShipmentLost", topic = "order", deferralCount = 10),
            unknownTypeEvent(4L, "ShipmentLost", topic = "order", deferralCount = 9)
        )
        whenever(outboxEventRepository.parkClaimedEvents(eq(listOf(1L, 2L)), any(), any(), any(), any(), any())).thenReturn(2)
        whenever(outboxEventRepository.parkClaimedEvents(eq(listOf(3L)), any(), any(), any(), any(), any())).thenReturn(1)
        whenever(outboxEventRepository.deferClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureLogs { recorder().deferOrParkUnknownTypes(events, claimedAt) }

        val processedAt = argumentCaptor<LocalDateTime>()
        val updatedAt = argumentCaptor<LocalDateTime>()
        verify(outboxEventRepository).parkClaimedEvents(
            ids = eq(listOf(1L, 2L)),
            failedStatus = eq("FAILED"),
            processedAt = processedAt.capture(),
            updatedAt = updatedAt.capture(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(claimedAt)
        )
        assertThat(processedAt.firstValue).isEqualTo(updatedAt.firstValue)
        verify(outboxEventRepository).parkClaimedEvents(eq(listOf(3L)), eq("FAILED"), any(), any(), eq("RETRYING"), eq(claimedAt))
        verify(outboxEventRepository).deferClaimedEvents(eq(listOf(4L)), any(), any(), any(), any(), any())
        verify(outboxMetrics, times(2)).recordOutboxFailed("payment")
        verify(outboxMetrics, times(1)).recordOutboxFailed("order")
        verify(outboxMetrics).recordOutboxDeferred(1)
        assertThat(logs.map { Triple(it.loggerName, it.level, it.formattedMessage) }).containsExactly(
            Triple(
                PUBLISHER_LOGGER_NAME,
                Level.WARN,
                "Outbox deferred 1 of 1 claimed events whose type this instance cannot convert, without using a retry; " +
                    "next attempt after 60000ms, parked after 10 deferrals: types={ShipmentLost=1}, ids=[4]"
            ),
            Triple(
                PUBLISHER_LOGGER_NAME,
                Level.ERROR,
                "Outbox parked 3 of 3 claimed events and excluded them from publishing: no instance that claimed them " +
                    "in at least 10 deferrals could convert their type; deploy a version that knows the type or " +
                    "correct the type name, then requeue them: types={ShipmentDelayed=2, ShipmentLost=1}, ids=[1, 2, 3]"
            )
        )
    }

    @Test
    fun 끝내기가_일부_행만_바꾸면_바뀐_수만_실패_지표에_올리고_나머지는_다시_선점됐다고_남긴다() {
        val events = listOf(
            unknownTypeEvent(1L, "ShipmentDelayed", deferralCount = 10),
            unknownTypeEvent(2L, "ShipmentDelayed", deferralCount = 10)
        )
        whenever(outboxEventRepository.parkClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureLogs { recorder().deferOrParkUnknownTypes(events, claimedAt) }

        verify(outboxMetrics, times(1)).recordOutboxFailed("payment")
        verify(outboxMetrics, never()).recordOutboxDeferred(any())
        verify(outboxEventRepository, never()).deferClaimedEvents(any(), any(), any(), any(), any(), any())
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.ERROR to "Outbox parked 1 of 2 claimed events and excluded them from publishing: no instance that " +
                "claimed them in at least 10 deferrals could convert their type; deploy a version that knows the type " +
                "or correct the type name, then requeue them: types={ShipmentDelayed=2}, ids=[1, 2]; " +
                "the rest were re-claimed after claim at $claimedAt"
        )
    }

    @Test
    fun 미룰_수_있는_횟수는_설정을_따르고_그_횟수에_닿은_이벤트부터_끝낸다() {
        val recorder = recorder().also { ReflectionTestUtils.setField(it, "unknownTypeMaxDeferrals", 2) }
        val events = listOf(
            unknownTypeEvent(1L, "ShipmentDelayed", deferralCount = 1),
            unknownTypeEvent(2L, "ShipmentDelayed", deferralCount = 2)
        )
        whenever(outboxEventRepository.deferClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(1)
        whenever(outboxEventRepository.parkClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureLogs { recorder.deferOrParkUnknownTypes(events, claimedAt) }

        verify(outboxEventRepository).deferClaimedEvents(eq(listOf(1L)), any(), any(), any(), any(), any())
        verify(outboxEventRepository).parkClaimedEvents(eq(listOf(2L)), any(), any(), any(), any(), any())
        assertThat(logs.map { it.formattedMessage }).anyMatch { it.contains("parked after 2 deferrals") }
            .anyMatch { it.contains("in at least 2 deferrals") }
    }

    @Test
    fun 모르는_타입을_미룰_때의_다음_시도_시각도_설정한_기다리는_시간을_따른다() {
        val recorder = recorder().also { ReflectionTestUtils.setField(it, "conversionRetryWaitMs", 1_500L) }
        whenever(outboxEventRepository.deferClaimedEvents(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureLogs { recorder.deferOrParkUnknownTypes(listOf(unknownTypeEvent(7L, "ShipmentDelayed")), claimedAt) }

        verify(outboxEventRepository)
            .deferClaimedEvents(any(), any(), eq(claimedAt.plusNanos(1_500_000_000)), any(), any(), any())
        assertThat(logs.single().formattedMessage).contains("next attempt after 1500ms")
    }

    @Test
    fun 기다리는_시간이_0_이하이거나_미룰_수_있는_횟수가_1보다_작으면_기동_점검에서_설정_키를_알려_주며_멈춘다() {
        val recorder = recorder()

        recorder.verifySettings()
        listOf(0L, -1L).forEach { waitMs ->
            ReflectionTestUtils.setField(recorder, "conversionRetryWaitMs", waitMs)

            assertThatThrownBy { recorder.verifySettings() }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage(
                    "Outbox publisher cannot start: outbox.publish.conversion-retry-wait-ms must be positive but was " +
                        "$waitMs; without a wait a full batch of events this instance cannot convert " +
                        "would be claimed again without end"
                )
        }
        ReflectionTestUtils.setField(recorder, "conversionRetryWaitMs", 60_000L)
        ReflectionTestUtils.setField(recorder, "unknownTypeMaxDeferrals", 1)
        recorder.verifySettings()
        listOf(0, -1).forEach { maxDeferrals ->
            ReflectionTestUtils.setField(recorder, "unknownTypeMaxDeferrals", maxDeferrals)

            assertThatThrownBy { recorder.verifySettings() }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage(
                    "Outbox publisher cannot start: outbox.publish.unknown-type-max-deferrals must be at least 1 but was " +
                        "$maxDeferrals; below 1 an event is parked the first time an instance without its schema claims it"
                )
        }
    }

    private fun unknownTypeEvent(id: Long, eventType: String, topic: String = "payment", deferralCount: Int = 0): OutboxEvent =
        OutboxEvent(
            aggregateType = "Payment",
            aggregateId = id.toString(),
            eventType = eventType,
            eventData = "{}",
            topic = topic,
            partitionKey = id.toString(),
            status = OutboxStatus.RETRYING
        ).also {
            ReflectionTestUtils.setField(it, "id", id)
            it.deferralCount = deferralCount
        }

    private fun stubConversionFailureMark(updated: Int) {
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        ).thenReturn(updated)
    }

    private fun conversionFailureNextAttemptAt(): LocalDateTime? {
        val nextAttemptAt = argumentCaptor<LocalDateTime>()
        verify(outboxEventRepository).markClaimedEventConversionFailed(
            any(), any(), anyOrNull(), any(), any(), anyOrNull(), nextAttemptAt.capture(), any(), any(), any()
        )
        return nextAttemptAt.firstValue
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
