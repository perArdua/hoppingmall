package com.hoppingmall.outbox.scheduler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.common.event.UnknownEventTypeException
import com.hoppingmall.outbox.domain.OutboxEvent
import com.hoppingmall.outbox.domain.OutboxStatus
import com.hoppingmall.outbox.metrics.OutboxMetrics
import com.hoppingmall.outbox.repository.OutboxEventRepository
import org.apache.avro.generic.GenericRecord
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.NotEnoughReplicasException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.TimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaOperations
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.core.ProducerFactory
import org.springframework.kafka.support.SendResult
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.SimpleTransactionStatus
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.random.Random

@DisplayName("OutboxEventPublisher")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OutboxEventPublisherTest {

    @Mock
    private lateinit var outboxEventRepository: OutboxEventRepository

    @Mock
    private lateinit var kafkaTemplate: KafkaTemplate<String, Any>

    @Mock
    private lateinit var outboxMetrics: OutboxMetrics

    @Mock
    private lateinit var avroEventConverter: AvroEventConverter

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    private lateinit var startupCheck: OutboxPublisherStartupCheck

    private lateinit var outboxEventPublisher: OutboxEventPublisher

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
        val claimer = OutboxEventClaimer(outboxEventRepository, transactionManager)
        startupCheck = OutboxPublisherStartupCheck(kafkaTemplate, claimer)
        val backoff = OutboxBrokerBackoff(outboxMetrics)
        val recorder = OutboxPublishResultRecorder(outboxEventRepository, outboxMetrics)
        outboxEventPublisher = OutboxEventPublisher(
            outboxEventRepository, avroEventConverter, transactionManager,
            backoff, startupCheck,
            recorder, claimer,
            OutboxClaimedEventDeliverer(
                transactionManager, backoff, recorder, claimer, OutboxKafkaSender(kafkaTemplate, claimer)
            )
        )
    }

    private fun createOutboxEvent(
        id: Long = 1L,
        status: OutboxStatus = OutboxStatus.RETRYING,
        retryCount: Int = 0,
        createdAt: LocalDateTime = LocalDateTime.now(),
        partitionKey: String? = "1",
        aggregateId: String = "1",
        aggregateType: String = "Payment"
    ): OutboxEvent {
        val event = OutboxEvent(
            aggregateType = aggregateType,
            aggregateId = aggregateId,
            eventType = "PaymentCompleted",
            eventData = """{"paymentId":1}""",
            topic = "payment",
            partitionKey = partitionKey,
            status = status,
            createdAt = createdAt
        )
        ReflectionTestUtils.setField(event, "id", id)
        if (retryCount > 0) {
            ReflectionTestUtils.setField(event, "retryCount", retryCount)
        }
        return event
    }

    private fun createSendResult(topic: String, key: String, avroRecord: Any): SendResult<String, Any> {
        return SendResult(
            ProducerRecord(topic, key, avroRecord),
            RecordMetadata(TopicPartition(topic, 0), 5L, 0, System.currentTimeMillis(), 0, 0)
        )
    }

    @Test
    fun 이미_처리된_이벤트는_건너뛴다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(status = OutboxStatus.RETRYING)
        ReflectionTestUtils.setField(event, "processed", true)

        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))

        publisher.publishEvent(1L, claimedAt)

        verifySkippedAfterRead(1L)
    }

    @Test
    fun RETRYING_상태가_아닌_이벤트는_건너뛴다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(status = OutboxStatus.PENDING)

        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))

        publisher.publishEvent(1L, claimedAt)

        verifySkippedAfterRead(1L)
    }

    @Test
    fun 존재하지_않는_이벤트ID는_무시한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)

        whenever(outboxEventRepository.findById(999L)).thenReturn(Optional.empty())

        publisher.publishEvent(999L, claimedAt)

        verifySkippedAfterRead(999L)
    }

    @Test
    fun 발행_실패_시_에러_메시지가_null이면_Unknown_error를_사용한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(retryCount = 0)

        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        whenever(avroEventConverter.convertJsonToAvro(event.eventType, event.eventData))
            .thenThrow(RuntimeException())
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        )
            .thenReturn(1)

        publisher.publishEvent(1L, claimedAt)

        assertThat(event.errorMessage).isEqualTo("Unknown error")
        assertThat(event.status).isEqualTo(OutboxStatus.FAILED)
        verify(outboxEventRepository).markClaimedEventConversionFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Unknown error"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = eq(null),
            nextAttemptAt = eq(claimedAt.plusSeconds(60)),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics).recordOutboxFailed("payment")
    }

    @Test
    fun 잠근_행을_한_번에_다시_읽어_생성_순서대로_발행한다() {
        val now = LocalDateTime.now()
        val later = createOutboxEvent(id = 1L, createdAt = now)
        val earlier = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(1))
        val alreadyDone = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(2))
        ReflectionTestUtils.setField(alreadyDone, "processed", true)
        val avroRecord = mock<GenericRecord>()
        val sendResult = createSendResult("payment", "1", avroRecord)

        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any()))
            .thenReturn(listOf(1L, 2L, 3L))
        whenever(
            outboxEventRepository.claimEventsForPublish(
                ids = eq(listOf(1L, 2L, 3L)),
                nextStatus = eq("RETRYING"),
                updatedAt = any(),
                pendingStatus = eq("PENDING"),
                failedStatus = eq("FAILED"),
                maxRetries = eq(3)
            )
        ).thenReturn(3)
        whenever(outboxEventRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(listOf(later, earlier, alreadyDone))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        val sentIds = mutableListOf<Long?>()
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord))).thenAnswer {
            CompletableFuture.completedFuture(sendResult)
        }
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
            callback.doInOperations(kafkaTemplate)
        }
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            sentIds.addAll(it.arguments[0] as List<Long>)
            2
        }

        outboxEventPublisher.publishPendingEvents()

        assertThat(sentIds).containsExactly(2L, 1L)
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxEventRepository, never()).findById(any())
    }

    @Test
    fun 잠근_행이_없으면_선점과_재조회를_하지_않는다() {
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(emptyList())

        outboxEventPublisher.publishPendingEvents()

        verify(outboxEventRepository, never()).claimEventsForPublish(any(), any(), any(), any(), any(), any())
        verify(outboxEventRepository, never()).findAllById(any())
    }

    @Test
    fun 일괄_선점_갱신_수가_잠근_행_수와_달라도_잠근_행만_다시_읽는다() {
        val notRetrying = createOutboxEvent(id = 1L, status = OutboxStatus.PENDING)

        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(0)
        whenever(outboxEventRepository.findAllById(listOf(1L))).thenReturn(listOf(notRetrying))

        outboxEventPublisher.publishPendingEvents()

        verify(avroEventConverter, never()).convertJsonToAvro(any(), any())
        verify(kafkaTemplate, never()).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
    }

    @Test
    fun 일괄_선점_뒤_한도를_넘기면_Kafka로_보내지_않고_재시도_없이_PENDING으로_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        stubSingleClaim(event) { clock.advanceMillis(MAX_CLAIM_AGE_MS + 1) }
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        runKafkaCallbackDirectly()

        publisher.publishPendingEvents()

        verify(outboxEventRepository).claimEventsForPublish(
            ids = eq(listOf(1L)),
            nextStatus = eq("RETRYING"),
            updatedAt = eq(LocalDateTime.ofInstant(START, clock.zone)),
            pendingStatus = eq("PENDING"),
            failedStatus = eq("FAILED"),
            maxRetries = eq(3)
        )
        verify(kafkaTemplate).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verify(kafkaTemplate, never()).send(any<String>(), any<String>(), any())
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
        assertThat(event.retryCount).isZero()
        assertThat(event.processed).isFalse()
    }

    @Test
    fun 일괄_선점_뒤_전송_중에_한도를_넘기면_커밋하지_않고_재시도_없이_PENDING으로_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        val avroRecord = mock<GenericRecord>()
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord))).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord))
        }
        var aborted = false
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
            try {
                callback.doInOperations(kafkaTemplate)
            } catch (e: RuntimeException) {
                aborted = true
                throw e
            }
        }

        publisher.publishPendingEvents()

        assertThat(aborted).isTrue()
        verify(kafkaTemplate).send(eq("payment"), eq("1"), eq(avroRecord))
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics, never()).recordOutboxPublished(any())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
        assertThat(event.retryCount).isZero()
    }

    @Test
    fun 일괄_선점_뒤_경과가_한도와_같으면_발행한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        val avroRecord = mock<GenericRecord>()
        stubSingleClaim(event) { clock.advanceMillis(MAX_CLAIM_AGE_MS) }
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord)))
            .thenReturn(CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord)))
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        verify(outboxEventRepository).markClaimedEventsProcessed(
            ids = eq(listOf(1L)),
            publishedStatus = eq("PUBLISHED"),
            processedAt = any(),
            updatedAt = any(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(LocalDateTime.ofInstant(START, clock.zone))
        )
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics).recordOutboxPublished("payment")
        verify(outboxMetrics).recordPublishLatency(event.createdAt)
    }

    @Test
    fun 한도_안이면_꽉_찬_배치_뒤에_다음_배치를_이어서_잠근다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val ids = (1L..100L).toList()
        val event = createOutboxEvent(id = 1L)
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(ids, emptyList())
        whenever(outboxEventRepository.claimEventsForPublish(eq(ids), any(), any(), any(), any(), any())).thenReturn(100)
        whenever(outboxEventRepository.findAllById(ids)).thenReturn(listOf(event))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord)))
            .thenReturn(CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord)))
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        verify(outboxEventRepository, times(2)).lockUnprocessedEventIds(any(), any(), any(), any(), any())
    }

    @Test
    fun 한도를_넘겨_버린_배치_뒤에는_꽉_찬_배치여도_이어_돌지_않는다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val ids = (1L..100L).toList()
        val event = createOutboxEvent(id = 1L)
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(ids, emptyList())
        whenever(outboxEventRepository.claimEventsForPublish(eq(ids), any(), any(), any(), any(), any())).thenReturn(100)
        whenever(outboxEventRepository.findAllById(ids)).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            listOf(event)
        }
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        runKafkaCallbackDirectly()

        publisher.publishPendingEvents()

        verify(outboxEventRepository, times(1)).lockUnprocessedEventIds(any(), any(), any(), any(), any())
        verify(kafkaTemplate, never()).send(any<String>(), any<String>(), any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
    }

    @Test
    fun 선점이_한도를_넘긴_뒤_Kafka_트랜잭션이_실패하면_FAILED로_바꾸지_않고_재시도_없이_되돌리고_백오프를_건다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            throw RuntimeException("producer fenced")
        }

        publisher.publishPendingEvents()

        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        assertThat(event.retryCount).isZero()
        assertThat(publisher.isBrokerBackingOff()).isTrue()
    }

    @Test
    fun 선점이_한도를_넘긴_뒤_메시지_쪽으로_실패하면_FAILED로_바꾸지_않고_재시도_없이_되돌리고_경고에_한도를_남긴다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            throw RecordTooLargeException("record too large")
        }

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        assertThat(warnings).anyMatch {
            it.contains("claim expired before failure handling (limit ${MAX_CLAIM_AGE_MS}ms)")
        }
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
        assertThat(event.retryCount).isZero()
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 브로커_실패_회차는_선점과_재조회와_되돌리기를_각자_트랜잭션_하나에서_하고_선점만_READ_COMMITTED로_연다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(RuntimeException("producer fenced"))

        publisher.publishPendingEvents()

        val definitions = argumentCaptor<TransactionDefinition>()
        verify(transactionManager, times(3)).getTransaction(definitions.capture())
        assertThat(definitions.allValues.map { it.isolationLevel }).containsExactly(
            TransactionDefinition.ISOLATION_READ_COMMITTED,
            TransactionDefinition.ISOLATION_DEFAULT,
            TransactionDefinition.ISOLATION_DEFAULT
        )
        verify(transactionManager, times(3)).commit(any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
    }

    @Test
    fun 선점이_한도_안일_때_메시지_쪽_실패면_FAILED로_바꾼다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(RecordTooLargeException("record too large"))
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)

        publisher.publishPendingEvents()

        assertThat(event.status).isEqualTo(OutboxStatus.FAILED)
        assertThat(event.retryCount).isEqualTo(1)
        assertThat(publisher.isBrokerBackingOff()).isFalse()
        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("record too large"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = eq(null),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(LocalDateTime.ofInstant(START, clock.zone))
        )
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics).recordOutboxFailed("payment")
    }

    @Test
    fun 기동_시_한도와_트랜잭션_제한_시간의_합이_stale_기준_이상이면_경고만_남기고_발행은_계속한다() {
        ReflectionTestUtils.setField(startupCheck, "staleThresholdMs", 60_000L)
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(emptyList())

        val warnings = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }
        outboxEventPublisher.publishPendingEvents()

        assertThat(warnings).hasSize(1)
        assertThat(warnings[0]).contains(
            "max-claim-age-ms(300000)",
            "transaction.timeout.ms(60000)",
            "broker-tx-cleanup-ms(10000)",
            "stale-threshold-ms(60000)"
        )
        verify(outboxEventRepository).lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())
    }

    @Test
    fun 기동_시_한도와_트랜잭션_제한_시간과_브로커_정리_주기의_합이_stale_기준과_같으면_경고한다() {
        ReflectionTestUtils.setField(startupCheck, "staleThresholdMs", 370_000L)

        val warnings = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }

        assertThat(warnings).hasSize(1)
        assertThat(warnings[0]).contains(
            "max-claim-age-ms(300000)",
            "transaction.timeout.ms(60000)",
            "broker-tx-cleanup-ms(10000)",
            "stale-threshold-ms(370000)"
        )
    }

    @Test
    fun 기동_시_세_값의_합이_stale_기준보다_1_작으면_경고하지_않는다() {
        ReflectionTestUtils.setField(startupCheck, "staleThresholdMs", 370_001L)

        val warnings = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }

        assertThat(warnings).isEmpty()
    }

    @Test
    fun 기동_시_브로커_정리_주기_설정을_바꾸면_그_값을_더해_부등식을_검사한다() {
        ReflectionTestUtils.setField(startupCheck, "brokerTxCleanupMs", 240_000L)
        val warned = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }

        ReflectionTestUtils.setField(startupCheck, "brokerTxCleanupMs", 239_999L)
        val passed = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }

        assertThat(warned).hasSize(1)
        assertThat(warned[0]).contains("broker-tx-cleanup-ms(240000)", "stale-threshold-ms(600000)")
        assertThat(passed).isEmpty()
    }

    @Test
    fun 기동_시_프로듀서_설정의_transaction_timeout_ms를_읽어_부등식을_검사한다() {
        val producerFactory = mock<ProducerFactory<String, Any>>()
        whenever(producerFactory.configurationProperties)
            .thenReturn(mapOf<String, Any>(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG to "300000"))
        whenever(kafkaTemplate.producerFactory).thenReturn(producerFactory)
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(emptyList())

        val warnings = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }
        outboxEventPublisher.publishPendingEvents()

        assertThat(warnings).hasSize(1)
        assertThat(warnings[0]).contains("transaction.timeout.ms(300000)", "stale-threshold-ms(600000)")
    }

    @Test
    fun 기동_시_기본값이면_부등식이_서서_경고를_남기지_않는다() {
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(emptyList())

        val warnings = captureWarnings { outboxEventPublisher.warnIfClaimAgeExceedsStaleWindow() }
        outboxEventPublisher.publishPendingEvents()

        assertThat(warnings).isEmpty()
    }

    @Test
    fun 기동_시_연결된_DB가_MySQL이면_로그_없이_통과하고_잠금_조회로_선점한다() {
        val publisher = publisherWith(dataSource(productName = "MySQL"))
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(emptyList())

        val logs = captureLogs(Level.INFO) { publisher.configureClaimMode() }
        publisher.publishPendingEvents()

        assertThat(logs).isEmpty()
        verify(outboxEventRepository).lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())
    }

    @Test
    fun 기동_시_연결된_DB가_MySQL이_아니면_무엇을_고칠지_알리는_예외로_멈춘다() {
        val publisher = publisherWith(dataSource(productName = "H2"))

        assertThatThrownBy { publisher.configureClaimMode() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage(
                "Outbox publisher cannot start: the connected database is H2, but its claim queries need MySQL; " +
                    "point spring.datasource.url at a MySQL database"
            )
        verify(kafkaTemplate, never()).producerFactory
    }

    @Test
    fun 기동_시_DB_제품_이름을_읽지_못하면_원인을_실은_예외로_멈춘다() {
        val failure = SQLException("connection refused")
        val dataSource = mock<DataSource>()
        whenever(dataSource.connection).thenThrow(failure)
        val publisher = publisherWith(dataSource)

        assertThatThrownBy { publisher.configureClaimMode() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage(
                "Outbox publisher cannot start: could not confirm that the connected database is MySQL " +
                    "(connection refused); check the datasource connection and start again"
            )
            .hasCause(failure)
        verify(kafkaTemplate, never()).producerFactory
    }

    @Test
    fun 기동_시_DataSource가_없으면_예외로_멈춘다() {
        assertThatThrownBy { outboxEventPublisher.configureClaimMode() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage(
                "Outbox publisher cannot start: no DataSource was injected, so it cannot confirm that the database is MySQL; " +
                    "register a MySQL DataSource bean"
            )
        verify(kafkaTemplate, never()).producerFactory
    }

    @Test
    fun 일괄_선점_시각은_마이크로초로_잘라_선점과_완료_조건에_같은_값을_쓴다() {
        val clock = MutableClock(START.plusNanos(123_456_789))
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        val avroRecord = mock<GenericRecord>()
        val claimedAt = LocalDateTime.ofInstant(START.plusNanos(123_456_000), clock.zone)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord)))
            .thenReturn(CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord)))
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        verify(outboxEventRepository).claimEventsForPublish(
            ids = eq(listOf(1L)),
            nextStatus = eq("RETRYING"),
            updatedAt = eq(claimedAt),
            pendingStatus = eq("PENDING"),
            failedStatus = eq("FAILED"),
            maxRetries = eq(3)
        )
        verify(outboxEventRepository).markClaimedEventsProcessed(
            ids = eq(listOf(1L)),
            publishedStatus = eq("PUBLISHED"),
            processedAt = any(),
            updatedAt = any(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(claimedAt)
        )
    }

    @Test
    fun 일괄_선점_완료_표시가_보낸_행보다_적게_바뀌면_경고를_남기고_지표는_행마다_기록한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val first = createOutboxEvent(id = 1L)
        val second = createOutboxEvent(id = 2L)
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L, 2L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(2)
        whenever(outboxEventRepository.findAllById(listOf(1L, 2L))).thenReturn(listOf(first, second))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord)))
            .thenReturn(CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord)))
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        assertThat(warnings).anyMatch { it.contains("marked 1 of 2 published events") }
        verify(outboxMetrics, times(2)).recordOutboxPublished("payment")
        verify(outboxMetrics, times(2)).recordPublishLatency(any())
    }

    @Test
    fun 변환에_실패한_행의_재시도가_소진되면_처리가_끝난_FAILED로_표시하고_실패_지표를_한_번_기록한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L, retryCount = 2)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(RuntimeException("bad json"))
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        )
            .thenReturn(1)

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        verify(outboxEventRepository).markClaimedEventConversionFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Max retries exceeded: bad json"),
            retryCount = eq(3),
            processed = eq(true),
            processedAt = eq(event.processedAt),
            nextAttemptAt = eq(null),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(LocalDateTime.ofInstant(START, clock.zone))
        )
        assertThat(event.processedAt).isNotNull()
        assertThat(warnings).noneMatch { it.contains("skipped failure mark") }
        verify(outboxMetrics).recordOutboxFailed("payment")
        verify(outboxMetrics, times(1)).recordOutboxFailed(any())
        verify(outboxMetrics, never()).recordOutboxPublished(any())
        verify(kafkaTemplate, never()).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
    }

    @Test
    fun 일괄_선점에서_변환에_실패한_행은_선점_시각_조건으로_실패를_표시한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L, retryCount = 2)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(RuntimeException("bad json"))
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        )
            .thenReturn(0)

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        verify(outboxEventRepository).markClaimedEventConversionFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Max retries exceeded: bad json"),
            retryCount = eq(3),
            processed = eq(true),
            processedAt = eq(event.processedAt),
            nextAttemptAt = eq(null),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(LocalDateTime.ofInstant(START, clock.zone))
        )
        assertThat(event.processedAt).isNotNull()
        assertThat(warnings).anyMatch { it.contains("skipped failure mark") }
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(kafkaTemplate, never()).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
    }

    @Test
    fun 복구용_선점_시각을_시계에서_마이크로초로_잘라_준다() {
        val clock = MutableClock(START.plusNanos(987_654_321))
        val publisher = batchClaimPublisher(clock)

        assertThat(publisher.staleClaimTimestamp())
            .isEqualTo(LocalDateTime.ofInstant(START.plusNanos(987_654_000), clock.zone))
    }

    @Test
    fun 복구_발행은_선점_뒤_한도_안이면_보내고_선점_시각_조건으로_완료를_표시한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(id = 1L)
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord))).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS)
            CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord))
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishEvent(1L, claimedAt)

        verify(outboxEventRepository).markClaimedEventsProcessed(
            ids = eq(listOf(1L)),
            publishedStatus = eq("PUBLISHED"),
            processedAt = any(),
            updatedAt = any(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics).recordOutboxPublished("payment")
    }

    @Test
    fun 복구_발행은_선점_뒤_한도를_넘기면_보내지_않고_재시도_없이_PENDING으로_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(id = 1L)
        whenever(outboxEventRepository.findById(1L)).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            Optional.of(event)
        }
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        runKafkaCallbackDirectly()

        val warnings = captureWarnings { publisher.publishEvent(1L, claimedAt) }

        assertThat(warnings).anyMatch { it.contains("stale claim expired after") }
        verify(kafkaTemplate, never()).send(any<String>(), any<String>(), any())
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verifyReleased(listOf(1L), claimedAt)
    }

    @Test
    fun 복구_발행은_전송_뒤_커밋_전에_한도를_넘기면_커밋하지_않는다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord))).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord))
        }
        var aborted = false
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
            try {
                callback.doInOperations(kafkaTemplate)
            } catch (e: RuntimeException) {
                aborted = true
                throw e
            }
        }

        publisher.publishEvent(1L, LocalDateTime.ofInstant(START, clock.zone))

        assertThat(aborted).isTrue()
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
    }

    @Test
    fun 복구_발행이_한도를_넘긴_뒤_Kafka가_실패하면_실패를_표시하지_않는다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L)
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            throw RuntimeException("producer fenced")
        }

        publisher.publishEvent(1L, LocalDateTime.ofInstant(START, clock.zone))

        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyReleased(listOf(1L), LocalDateTime.ofInstant(START, clock.zone))
    }

    @Test
    fun 복구_발행이_한도_안에서_메시지_쪽_실패면_선점_시각_조건으로_실패를_표시한다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(id = 1L)
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(RecordTooLargeException("record too large"))
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)

        publisher.publishEvent(1L, claimedAt)

        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("record too large"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = eq(null),
            updatedAt = eq(event.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
    }

    @Test
    fun 브로커_실패는_재시도_횟수를_올리지_않고_선점_시각_조건으로_PENDING으로_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val event = createOutboxEvent(id = 1L, retryCount = 2)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(KafkaException("Failed to construct kafka producer"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(1L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(LocalDateTime.ofInstant(START, clock.zone))
        )
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verify(outboxEventRepository, never()).save(any<OutboxEvent>())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verify(outboxMetrics).recordBrokerFailure()
        assertThat(event.retryCount).isEqualTo(2)
        assertThat(event.processed).isFalse()
        assertThat(publisher.isBrokerBackingOff()).isTrue()
    }

    @Test
    fun 브로커_실패로_되돌릴_때_다른_쪽이_다시_선점한_행은_건너뛰고_경고를_남긴다() {
        val publisher = batchClaimPublisher(MutableClock(START))
        stubSingleClaim(createOutboxEvent(id = 1L))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(TimeoutException("Timeout expired after 60000ms while awaiting InitProducerId"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(0)

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        assertThat(warnings).anyMatch { it.contains("released 0 of 1 claimed events") }
        assertThat(warnings).anyMatch { it.contains("paused for 1000ms after a broker-side failure") }
    }

    @Test
    fun 배치에_나쁜_행이_하나_있으면_그_행만_재시도_횟수가_오르고_나머지는_발행된다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val now = LocalDateTime.now()
        val first = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "k1")
        val bad = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "bad")
        val third = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "k3")
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L, 2L, 3L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(3)
        whenever(outboxEventRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(listOf(first, bad, third))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), eq(avroRecord))).thenAnswer { invocation ->
            val key = invocation.arguments[1] as String
            if (key == "bad") {
                CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("record too large"))
            } else {
                CompletableFuture.completedFuture(createSendResult("payment", key, avroRecord))
            }
        }
        runKafkaCallbackDirectly()
        val published = mutableListOf<Long>()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val ids = it.arguments[0] as List<Long>
            published.addAll(ids)
            ids.size
        }
        val failedIds = mutableListOf<Long>()
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenAnswer {
                failedIds.add(it.arguments[0] as Long)
                1
            }

        publisher.publishPendingEvents()

        assertThat(published).containsExactly(1L, 3L)
        assertThat(failedIds).containsExactly(2L)
        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(2L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = anyOrNull(),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = anyOrNull(),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        assertThat(bad.retryCount).isEqualTo(1)
        assertThat(bad.errorMessage).contains("record too large")
        assertThat(first.retryCount).isZero()
        assertThat(third.retryCount).isZero()
        verify(outboxMetrics, times(1)).recordOutboxFailed("payment")
        verify(outboxMetrics, times(2)).recordOutboxPublished("payment")
        verify(outboxMetrics, never()).recordBrokerFailure()
        verify(outboxEventRepository, never()).releaseClaimedEvents(any(), any(), any(), any(), any())
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 하나씩_보내다가_브로커_실패가_나면_남은_행은_PENDING으로_되돌리고_멈춘다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val now = LocalDateTime.now()
        val bad = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "bad")
        val second = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "k2")
        val third = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "k3")
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L, 2L, 3L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(3)
        whenever(outboxEventRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(listOf(bad, second, third))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        val secondSends = AtomicInteger()
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), eq(avroRecord))).thenAnswer { invocation ->
            val key = invocation.arguments[1] as String
            when {
                key == "bad" ->
                    CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("record too large"))
                key == "k2" && secondSends.incrementAndGet() > 1 ->
                    CompletableFuture.failedFuture<SendResult<String, Any>>(TimeoutException("Expiring 1 record(s)"))
                else -> CompletableFuture.completedFuture(createSendResult("payment", key, avroRecord))
            }
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = anyOrNull(),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = anyOrNull(),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(2L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(3L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(kafkaTemplate, times(1)).send(eq("payment"), eq("k3"), eq(avroRecord))
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        assertThat(second.retryCount).isZero()
        assertThat(third.retryCount).isZero()
        verify(outboxMetrics).recordBrokerFailure()
        assertThat(publisher.isBrokerBackingOff()).isTrue()
    }

    @Test
    fun 하나씩_보내다가_선점_한도를_넘기면_보내지_않은_행은_재시도_없이_되돌리고_멈춘다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val now = LocalDateTime.now()
        val bad = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(2), partitionKey = "bad")
        val second = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(1), partitionKey = "k2")
        val avroRecord = mock<GenericRecord>()
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L, 2L))
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(2)
        whenever(outboxEventRepository.findAllById(listOf(1L, 2L))).thenReturn(listOf(bad, second))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), eq(avroRecord))).thenAnswer { invocation ->
            val key = invocation.arguments[1] as String
            if (key == "bad") {
                CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("record too large"))
            } else {
                CompletableFuture.completedFuture(createSendResult("payment", key, avroRecord))
            }
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenAnswer {
                clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
                1
            }

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(1)).send(eq("payment"), eq("k2"), eq(avroRecord))
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        verifyReleased(listOf(2L), LocalDateTime.ofInstant(START, clock.zone))
        assertThat(second.retryCount).isZero()
    }

    @Test
    fun 백오프_중에는_예약_실행과_깨우기_모두_발행하지_않는다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        stubSingleClaim(createOutboxEvent(id = 1L))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(KafkaException("Failed to construct kafka producer"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        val waker = OutboxPublishWaker(publisher)

        try {
            publisher.publishPendingEvents()
            publisher.publishPendingEvents()
            waker.wake()

            verify(outboxEventRepository, Mockito.after(300).times(1)).lockUnprocessedEventIds(any(), any(), any(), any(), any())
            assertThat(publisher.isBrokerBackingOff()).isTrue()

            clock.advanceMillis(1_000)
            waker.wake()

            verify(outboxEventRepository, timeout(1_000).times(2)).lockUnprocessedEventIds(any(), any(), any(), any(), any())
        } finally {
            waker.shutdown()
        }
    }

    @Test
    fun 브로커가_돌아와_한_번_발행에_성공하면_백오프_단계가_처음으로_돌아간다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val avroRecord = mock<GenericRecord>()
        stubSingleClaim(createOutboxEvent(id = 1L))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(avroRecord)
        whenever(kafkaTemplate.send(eq("payment"), eq("1"), eq(avroRecord)))
            .thenReturn(CompletableFuture.completedFuture(createSendResult("payment", "1", avroRecord)))
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(TimeoutException("broker down"))
            .thenAnswer { invocation ->
                @Suppress("UNCHECKED_CAST")
                val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
                callback.doInOperations(kafkaTemplate)
            }
            .thenThrow(TimeoutException("broker down"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()
        clock.advanceMillis(1_000)
        publisher.publishPendingEvents()
        assertThat(publisher.isBrokerBackingOff()).isFalse()
        publisher.publishPendingEvents()
        clock.advanceMillis(999)
        assertThat(publisher.isBrokerBackingOff()).isTrue()
        clock.advanceMillis(1)

        assertThat(publisher.isBrokerBackingOff()).isFalse()
        verify(outboxEventRepository, times(1)).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        verify(outboxMetrics, times(2)).recordBrokerFailure()
    }

    @Test
    fun 격리_회차에서_혼자_실패한_머리는_처음엔_재시도_없이_되돌리고_다음_격리_회차에도_혼자_실패하면_재시도를_쓴다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val poison = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(4), partitionKey = "a")
        val other = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(3), partitionKey = "b")
        val third = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(2), partitionKey = "c")
        val sameKeyAsPoison = createOutboxEvent(id = 4L, createdAt = now.minusSeconds(1), partitionKey = "a")
        val poisonRecord = mock<GenericRecord>()
        stubClaim(poison, other, third, sameKeyAsPoison)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenAnswer {
            if ((it.arguments[1] as String).contains("poison")) poisonRecord else mock<GenericRecord>()
        }
        ReflectionTestUtils.setField(poison, "eventData", """{"poison":true}""")
        stubSendsFailing(setOf(poisonRecord)) { TimeoutException("Topic missing not present in metadata after 60000 ms.") }
        runKafkaCallbackDirectly()
        val published = mutableListOf<List<Long>>()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val ids = it.arguments[0] as List<Long>
            published.add(ids)
            ids.size
        }
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)

        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)
        val firstClaim = LocalDateTime.ofInstant(clock.instant(), clock.zone)
        publisher.publishPendingEvents()

        assertThat(published).containsExactly(listOf(2L, 3L))
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verifyReleased(listOf(1L), firstClaim)
        verifyReleased(listOf(4L), firstClaim)
        assertThat(poison.retryCount).isZero()
        assertThat(backoff.shouldIsolateEvents()).isFalse()

        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)
        val secondClaim = LocalDateTime.ofInstant(clock.instant(), clock.zone)
        publisher.publishPendingEvents()

        assertThat(published).containsExactly(listOf(2L, 3L), listOf(2L, 3L))
        verify(outboxEventRepository).markClaimedEventFailed(
            id = eq(1L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = anyOrNull(),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = anyOrNull(),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(secondClaim)
        )
        verifyReleased(listOf(4L), secondClaim)
        assertThat(poison.retryCount).isEqualTo(1)
        assertThat(sameKeyAsPoison.retryCount).isZero()
        verify(kafkaTemplate, times(4)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
    }

    @Test
    fun 전체_장애에서_전송마다_60초가_걸려도_격리_회차는_두_번만_보내고_모든_행을_재시도_없이_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        ReflectionTestUtils.setField(ReflectionTestUtils.getField(publisher, "claimer")!!, "maxClaimAgeMs", 300_000L)
        val now = LocalDateTime.now()
        val events = (1L..5L).map { createOutboxEvent(id = it, createdAt = now.minusSeconds(10 - it), partitionKey = "k$it") }
        stubClaim(*events.toTypedArray())
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            clock.advanceMillis(60_000)
            throw TimeoutException("Topic payment not present in metadata after 60000 ms.")
        }
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(5)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)
        val claimedAt = LocalDateTime.ofInstant(clock.instant(), clock.zone)

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(2)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verifyReleased(listOf(1L, 2L, 3L, 4L, 5L), claimedAt)
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        assertThat(events).allMatch { it.retryCount == 0 }
        assertThat(backoff.isBackingOff()).isTrue()
    }

    @Test
    fun 부분_장애로_머리와_나머지가_함께_실패하면_아무것도_재시도를_쓰지_않고_머리_의심도_잊는다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(2), partitionKey = "a")
        val other = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(1), partitionKey = "b")
        stubClaim(head, other)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(NotEnoughReplicasException("Messages are rejected since there are fewer in-sync replicas than required."))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        backoff.recordIsolatedHeadFailure(1L)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verifyReleased(listOf(1L, 2L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        assertThat(head.retryCount).isZero()
        assertThat(other.retryCount).isZero()
        assertThat(backoff.recordIsolatedHeadFailure(1L)).isFalse()
    }

    @Test
    fun 격리_회차에서_머리가_나가면_회복으로_보고_같은_회차에_나머지를_한_배치로_보낸다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val events = (1L..3L).map { createOutboxEvent(id = it, createdAt = now.minusSeconds(10 - it), partitionKey = "k$it") }
        stubClaim(*events.toTypedArray())
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        stubSendsFailing(emptySet()) { IllegalStateException("unused") }
        runKafkaCallbackDirectly()
        val published = mutableListOf<List<Long>>()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val ids = it.arguments[0] as List<Long>
            published.add(ids)
            ids.size
        }
        backoff.recordIsolatedHeadFailure(1L)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        assertThat(published).containsExactly(listOf(1L), listOf(2L, 3L))
        verify(kafkaTemplate, times(2)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        assertThat(backoff.shouldIsolateEvents()).isFalse()
        assertThat(backoff.isBackingOff()).isFalse()
        assertThat(backoff.recordIsolatedHeadFailure(1L)).isFalse()
        verify(outboxEventRepository, never()).releaseClaimedEvents(any(), any(), any(), any(), any())
    }

    @Test
    fun 격리_회차에서_머리가_메시지_쪽으로_실패하면_머리에_재시도를_쓰고_같은_키는_되돌리고_나머지는_보낸다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "a")
        val other = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "b")
        val sameKey = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "a")
        val badRecord = mock<GenericRecord>()
        stubClaim(head, other, sameKey)
        whenever(avroEventConverter.convertJsonToAvro(any(), any()))
            .thenReturn(badRecord, mock<GenericRecord>(), mock<GenericRecord>())
        stubSendsFailing(setOf(badRecord)) { RecordTooLargeException("record too large") }
        runKafkaCallbackDirectly()
        val published = mutableListOf<List<Long>>()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val ids = it.arguments[0] as List<Long>
            published.add(ids)
            ids.size
        }
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        assertThat(published).containsExactly(listOf(2L))
        assertThat(head.retryCount).isEqualTo(1)
        assertThat(sameKey.retryCount).isZero()
        verifyReleased(listOf(3L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
    }

    @Test
    fun 격리_회차에서_머리만_있고_같은_키_행뿐이면_비교할_수_없어_모두_되돌리고_물러난다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(2), partitionKey = "a")
        val sameKey = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(1), partitionKey = "a")
        stubClaim(head, sameKey)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(TimeoutException("broker down"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(1)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verifyReleased(listOf(1L, 2L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        assertThat(backoff.isBackingOff()).isTrue()
    }

    @Test
    fun 격리_회차에서_나머지가_메시지_쪽으로_거부되면_머리는_재시도_없이_되돌리고_나머지는_한_건씩_보낸다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "a")
        val bad = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "b")
        val good = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "c")
        val headRecord = mock<GenericRecord>()
        val badRecord = mock<GenericRecord>()
        stubClaim(head, bad, good)
        whenever(avroEventConverter.convertJsonToAvro(any(), any()))
            .thenReturn(headRecord, badRecord, mock<GenericRecord>())
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), any())).thenAnswer { invocation ->
            when (invocation.arguments[2]) {
                headRecord -> CompletableFuture.failedFuture<SendResult<String, Any>>(TimeoutException("partition offline"))
                badRecord -> CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("too large"))
                else -> CompletableFuture.completedFuture(createSendResult("payment", "c", invocation.arguments[2]))
            }
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        val claimedAt = LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone)
        verifyReleased(listOf(1L), claimedAt)
        assertThat(head.retryCount).isZero()
        assertThat(bad.retryCount).isEqualTo(1)
        verify(outboxEventRepository).markClaimedEventsProcessed(
            ids = eq(listOf(3L)),
            publishedStatus = any(),
            processedAt = any(),
            updatedAt = any(),
            claimedStatus = any(),
            claimedAt = eq(claimedAt)
        )
    }

    @Test
    fun 격리_회차에서_머리와_나머지가_모두_브로커_쪽으로_실패하면_장애로_보고_재시도_없이_모두_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val claimedAt = LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone)
        val now = LocalDateTime.now()
        val first = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(2), partitionKey = "a")
        val second = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(1), partitionKey = "b")
        stubClaim(first, second)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(KafkaException("Failed to construct kafka producer"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(2)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(1L, 2L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        assertThat(first.retryCount).isZero()
        assertThat(second.retryCount).isZero()
        assertThat(backoff.isBackingOff()).isTrue()
        assertThat(backoff.shouldIsolateEvents()).isTrue()
    }

    @Test
    fun 격리_회차에서_머리와_나머지를_보내는_동안_DB_트랜잭션이_열려_있지_않다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(2), partitionKey = "a")
        val rest = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(1), partitionKey = "b")
        stubClaim(head, rest)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        var openTransactions = 0
        whenever(transactionManager.getTransaction(any())).thenAnswer {
            openTransactions++
            SimpleTransactionStatus()
        }
        whenever(transactionManager.commit(any())).thenAnswer {
            openTransactions--
            null
        }
        val openWhileSending = mutableListOf<Int>()
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            openWhileSending.add(openTransactions)
            throw KafkaException("Failed to construct kafka producer")
        }
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        assertThat(openWhileSending).containsExactly(0, 0)
        assertThat(openTransactions).isZero()
        verifyReleased(listOf(1L, 2L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
    }

    @Test
    fun 한_건씩_다시_보낼_때_실패한_행과_같은_키의_뒤_행은_보내지_않고_재시도_없이_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val now = LocalDateTime.now()
        val firstOfA = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "a")
        val firstOfB = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "b")
        val secondOfA = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "a")
        val badRecord = mock<GenericRecord>()
        stubClaim(firstOfA, firstOfB, secondOfA)
        whenever(avroEventConverter.convertJsonToAvro(any(), any()))
            .thenReturn(badRecord, mock<GenericRecord>(), mock<GenericRecord>())
        stubSendsFailing(setOf(badRecord)) { RecordTooLargeException("record too large") }
        runKafkaCallbackDirectly()
        val published = mutableListOf<Long>()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val ids = it.arguments[0] as List<Long>
            published.addAll(ids)
            ids.size
        }
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        assertThat(published).containsExactly(2L)
        verify(kafkaTemplate, times(3)).send(eq("payment"), eq("a"), any())
        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(3L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        assertThat(firstOfA.retryCount).isEqualTo(1)
        assertThat(secondOfA.retryCount).isZero()
        verify(outboxMetrics, never()).recordBrokerFailure()
    }

    @Test
    fun Kafka_트랜잭션이_결과_없이_끝나면_커밋_여부를_모르므로_행을_되돌리지_않고_ERROR를_남긴다() {
        val publisher = batchClaimPublisher(MutableClock(START))
        val event = createOutboxEvent(id = 1L)
        stubSingleClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenReturn(null)

        val errors = captureLogs(Level.ERROR) { publisher.publishPendingEvents() }

        assertThat(errors).anyMatch { it.contains("returned no result") && it.contains("ids=[1]") }
        verify(outboxEventRepository, never()).releaseClaimedEvents(any(), any(), any(), any(), any())
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        assertThat(event.retryCount).isZero()
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 격리_회차에서_결과_없이_끝난_전송의_행만_선점한_채로_두고_시도하지_않은_행은_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "a")
        val second = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "b")
        val third = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "a")
        stubClaim(head, second, third)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenReturn(null).thenThrow(TimeoutException("broker down")).thenReturn(null)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)
        val firstClaim = LocalDateTime.ofInstant(clock.instant(), clock.zone)

        publisher.publishPendingEvents()

        verifyReleased(listOf(2L, 3L), firstClaim)

        clock.advanceMillis(60_000)
        val secondClaim = LocalDateTime.ofInstant(clock.instant(), clock.zone)
        publisher.publishPendingEvents()

        verifyReleased(listOf(1L, 3L), secondClaim)
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun 브로커_실패_뒤_되돌리기가_DB_오류로_실패해도_백오프는_건다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        stubSingleClaim(createOutboxEvent(id = 1L))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(KafkaException("Failed to construct kafka producer"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any()))
            .thenThrow(IllegalStateException("database down"))

        assertThatThrownBy { publisher.publishPendingEvents() }.hasMessage("database down")

        assertThat(publisher.isBrokerBackingOff()).isTrue()
        verify(outboxMetrics).recordBrokerFailure()
    }

    @Test
    fun 백오프가_5분_넘게_이어지면_첫_선점_행_id와_함께_ERROR를_5분에_한_번만_남긴다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        stubSingleClaim(createOutboxEvent(id = 1L))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(KafkaException("Failed to construct kafka producer"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        backoff.recordFailure()
        clock.advanceMillis(300_001)

        val errors = captureLogs(Level.ERROR) {
            publisher.publishPendingEvents()
            clock.advanceMillis(31_000)
            publisher.publishPendingEvents()
        }.filter { it.contains("has been backing off") }

        assertThat(errors).hasSize(1)
        assertThat(errors[0]).contains("2 consecutive broker-side failures", "first claimed event id=1")
        verify(outboxEventRepository, times(2)).lockUnprocessedEventIds(any(), any(), any(), any(), any())
    }

    @Test
    fun 복구_발행이_브로커_실패면_재시도_횟수를_올리지_않고_선점_시각_조건으로_PENDING으로_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = createOutboxEvent(id = 1L, retryCount = 2)
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenThrow(KafkaException("Failed to construct kafka producer"))
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishEvent(1L, claimedAt)

        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(listOf(1L)),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        assertThat(event.retryCount).isEqualTo(2)
        assertThat(event.processed).isFalse()
        assertThat(publisher.isBrokerBackingOff()).isTrue()
    }

    @Test
    fun 복구_발행이_Kafka로_보내는_동안_DB_트랜잭션이_열려_있지_않다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(createOutboxEvent(id = 1L)))
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)
        var openTransactions = 0
        whenever(transactionManager.getTransaction(any())).thenAnswer {
            openTransactions++
            SimpleTransactionStatus()
        }
        whenever(transactionManager.commit(any())).thenAnswer {
            openTransactions--
            null
        }
        Mockito.lenient().`when`(transactionManager.rollback(any())).thenAnswer {
            openTransactions--
            null
        }
        val openWhileSending = mutableListOf<Int>()
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            openWhileSending.add(openTransactions)
            throw KafkaException("Failed to construct kafka producer")
        }

        publisher.publishEvent(1L, LocalDateTime.ofInstant(START, clock.zone))

        assertThat(openWhileSending).containsExactly(0)
        assertThat(openTransactions).isZero()
    }

    @Test
    fun 격리_회차에서_머리를_보내기_전에_한도를_넘기면_아무것도_보내지_않고_모두_재시도_없이_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS)
            mock<GenericRecord>()
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(3)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        verify(kafkaTemplate, times(1)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verify(kafkaTemplate, never()).send(any<String>(), any<String>(), any())
        verifyReleased(listOf(1L, 2L, 3L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        assertThat(warnings).contains(
            "Outbox batch claim expired after 3000ms (limit 1000ms); " +
                "aborted Kafka transaction and released 1 events to PENDING: ids=[1]"
        )
        assertThat(events).allMatch { it.retryCount == 0 }
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 격리_회차에서_나머지를_보내는_중에_한도를_넘기면_커밋하지_않고_모두_재시도_없이_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), any())).thenAnswer { invocation ->
            val key = invocation.arguments[1] as String
            if (key == "a") {
                CompletableFuture.failedFuture<SendResult<String, Any>>(TimeoutException("partition offline"))
            } else {
                clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
                CompletableFuture.completedFuture(createSendResult("payment", key, invocation.arguments[2]))
            }
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(3)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        val warnings = captureWarnings { publisher.publishPendingEvents() }

        verify(kafkaTemplate, times(1)).send(eq("payment"), eq("b"), any())
        verifyReleased(listOf(1L, 2L, 3L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        assertThat(warnings).contains(
            "Outbox batch claim expired after 1001ms (limit 1000ms); " +
                "aborted Kafka transaction and released 1 events to PENDING: ids=[2]"
        )
        assertThat(events).allMatch { it.retryCount == 0 }
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 하나씩_보내다가_커밋_여부를_모르는_행이_나오면_그_행만_선점한_채로_두고_남은_행은_되돌리고_멈춘다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val now = LocalDateTime.now()
        val rejected = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(4), partitionKey = "a")
        val heldBack = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(3), partitionKey = "a")
        val unconfirmed = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(2), partitionKey = "b")
        val untried = createOutboxEvent(id = 4L, createdAt = now.minusSeconds(1), partitionKey = "c")
        val rejectedRecord = mock<GenericRecord>()
        stubClaim(rejected, heldBack, unconfirmed, untried)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(rejectedRecord, mock<GenericRecord>())
        stubSendsFailing(setOf(rejectedRecord)) { RecordTooLargeException("record too large") }
        val kafkaTransactions = AtomicInteger()
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
            if (kafkaTransactions.incrementAndGet() == 3) null else callback.doInOperations(kafkaTemplate)
        }
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)

        publisher.publishPendingEvents()

        assertThat(kafkaTransactions.get()).isEqualTo(3)
        verifyReleased(listOf(2L, 4L), LocalDateTime.ofInstant(START, clock.zone))
        verify(outboxEventRepository, times(1)).releaseClaimedEvents(any(), any(), any(), any(), any())
        verify(outboxEventRepository, never()).markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())
        assertThat(listOf(rejected, heldBack, unconfirmed, untried).map { it.retryCount }).containsExactly(1, 0, 0, 0)
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 파티션_키가_없는_행은_같은_애그리거트끼리_순서를_지켜_실패한_행의_뒤_행만_되돌린다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val now = LocalDateTime.now()
        val rejected = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(4), partitionKey = null, aggregateId = "10")
        val sameAggregate = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(3), partitionKey = null, aggregateId = "10")
        val otherAggregate = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(2), partitionKey = null, aggregateId = "20")
        val otherType = createOutboxEvent(
            id = 4L, createdAt = now.minusSeconds(1), partitionKey = null, aggregateId = "10", aggregateType = "Order"
        )
        val rejectedRecord = mock<GenericRecord>()
        stubClaim(rejected, sameAggregate, otherAggregate, otherType)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(rejectedRecord, mock<GenericRecord>())
        stubSendsFailing(setOf(rejectedRecord)) { RecordTooLargeException("record too large") }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        verifyReleased(listOf(2L), claimedAt)
        listOf(3L, 4L).forEach { id ->
            verify(outboxEventRepository).markClaimedEventsProcessed(
                ids = eq(listOf(id)),
                publishedStatus = any(),
                processedAt = any(),
                updatedAt = any(),
                claimedStatus = any(),
                claimedAt = eq(claimedAt)
            )
        }
        assertThat(rejected.retryCount).isEqualTo(1)
        assertThat(sameAggregate.retryCount).isZero()
    }

    @Test
    fun 격리_회차에서_모든_행이_변환에_실패하면_Kafka로_보내지_않는다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val event = createOutboxEvent(id = 1L)
        stubClaim(event)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(IllegalArgumentException("unknown schema"))
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        )
            .thenReturn(1)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verifyNoInteractions(kafkaTemplate)
        verify(outboxEventRepository, never()).releaseClaimedEvents(any(), any(), any(), any(), any())
        assertThat(event.retryCount).isEqualTo(1)
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 격리_회차에서_머리가_한도를_넘겨_메시지_쪽으로_실패하면_나머지를_보내지_않고_모두_재시도_없이_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), any())).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("record too large"))
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(1, 2)
        backoff.recordIsolatedHeadFailure(1L)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        val claimedAt = LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone)
        verify(kafkaTemplate, times(1)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verifyReleased(listOf(1L), claimedAt)
        verifyReleased(listOf(2L, 3L), claimedAt)
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        assertThat(events).allMatch { it.retryCount == 0 }
        assertThat(publisher.isBrokerBackingOff()).isFalse()
        assertThat(backoff.recordIsolatedHeadFailure(1L)).isFalse()
    }

    @Test
    fun 격리_회차에서_머리의_실패를_기록하다가_한도를_넘기면_나머지는_보내지_않고_재시도_없이_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), any())).thenReturn(
            CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("record too large"))
        )
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenAnswer {
                clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
                1
            }
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        backoff.recordIsolatedHeadFailure(1L)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(1)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verifyReleased(listOf(2L, 3L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        verify(outboxEventRepository, times(1)).releaseClaimedEvents(any(), any(), any(), any(), any())
        assertThat(events.map { it.retryCount }).containsExactly(1, 0, 0)
        assertThat(backoff.recordIsolatedHeadFailure(1L)).isFalse()
    }

    @Test
    fun 격리_회차에서_머리가_한도를_넘겨_브로커_쪽으로_실패하면_나머지를_보내지_않고_모두_되돌리고_물러난다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer {
            clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            throw KafkaException("Failed to construct kafka producer")
        }
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(3)
        backoff.recordIsolatedHeadFailure(1L)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(1)).executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        verifyReleased(listOf(1L, 2L, 3L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        assertThat(events).allMatch { it.retryCount == 0 }
        assertThat(publisher.isBrokerBackingOff()).isTrue()
        assertThat(backoff.recordIsolatedHeadFailure(1L)).isFalse()
    }

    @Test
    fun 격리_회차에서_나머지가_메시지_쪽으로_거부되면_머리와_같은_키의_행을_함께_되돌린다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), any())).thenReturn(
            CompletableFuture.failedFuture<SendResult<String, Any>>(TimeoutException("partition offline")),
            CompletableFuture.failedFuture<SendResult<String, Any>>(RecordTooLargeException("record too large"))
        )
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any()))
            .thenReturn(1)
        whenever(outboxEventRepository.releaseClaimedEvents(any(), any(), any(), any(), any())).thenReturn(2)
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)

        publisher.publishPendingEvents()

        verifyReleased(listOf(1L, 3L), LocalDateTime.ofInstant(START.plusSeconds(60), clock.zone))
        verify(outboxEventRepository, times(1)).releaseClaimedEvents(any(), any(), any(), any(), any())
        assertThat(events.map { it.retryCount }).containsExactly(0, 1, 0)
        assertThat(publisher.isBrokerBackingOff()).isFalse()
    }

    @Test
    fun 꽉_찬_배치를_선점이_한도를_넘긴_뒤_전송이_실패하면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE_AFTER_EXPIRY)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_브로커_실패로_되돌리면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_하나씩_보내다가_한도를_넘기면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT_THEN_EXPIRED)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_하나씩_보내다가_브로커_실패가_나면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.BROKER_FAILURE)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_하나씩_보내다가_커밋_여부를_모르는_행이_나오면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.NO_RESULT)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_하나씩_보내서_거부된_행이_남으면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리를_보내기_전에_한도를_넘기면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.EXPIRED_BEFORE_SEND, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리의_커밋_여부를_모르면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.NO_RESULT, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리가_한도를_넘겨_거부되면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE_AFTER_EXPIRY, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리만_거부되고_나머지가_나가도_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리가_한도를_넘겨_브로커_쪽으로_실패하면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE_AFTER_EXPIRY, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리만_브로커_쪽으로_실패하고_나머지가_나가도_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.SENT, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_머리와_나머지가_모두_브로커_쪽으로_실패하면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.BROKER_FAILURE, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_나머지가_거부되면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.MESSAGE_FAILURE, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_나머지를_보내기_전에_한도를_넘기면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.EXPIRED_BEFORE_SEND, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치를_격리_회차에서_나머지의_커밋_여부를_모르면_다음_배치를_잠그지_않는다() {
        publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.NO_RESULT, isolated = true)

        verifyLockedBatches(1)
    }

    @Test
    fun 꽉_찬_배치가_묶음은_거부됐지만_하나씩은_모두_나가면_다음_배치를_이어서_잠근다() {
        publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT, KafkaAttempt.SENT, KafkaAttempt.SENT)

        verifyLockedBatches(2)
    }

    @Test
    fun 꽉_찬_배치가_격리_회차에서_머리와_나머지가_모두_나가면_다음_배치를_이어서_잠근다() {
        publishFullBatch(KafkaAttempt.SENT, KafkaAttempt.SENT, isolated = true)

        verifyLockedBatches(2)
    }

    @Test
    fun 꽉_찬_배치가_모두_변환에_실패하면_다음_배치를_이어서_잠근다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        stubFullBatch()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(IllegalArgumentException("unknown schema"))

        batchClaimPublisher(clock, backoff).publishPendingEvents()

        verifyLockedBatches(2)
        verifyNoInteractions(kafkaTemplate)
    }

    @Test
    fun 꽉_찬_배치가_격리_회차에서_모두_변환에_실패하면_다음_배치를_이어서_잠근다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        stubFullBatch()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(IllegalArgumentException("unknown schema"))
        startIsolatedRound(backoff, clock)

        batchClaimPublisher(clock, backoff).publishPendingEvents()

        verifyLockedBatches(2)
        verifyNoInteractions(kafkaTemplate)
    }

    @Test
    fun 묶음이_메시지_쪽으로_거부되면_하나씩_보낸다고_WARN을_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT, KafkaAttempt.SENT, KafkaAttempt.SENT)

        assertLogged(
            logs,
            Level.WARN,
            "Outbox batch of 3 events was rejected for a message-side reason; " +
                "publishing them one by one so only the rejected events use a retry"
        )
    }

    @Test
    fun 하나씩_보내다가_한도를_넘기면_되돌린_행을_WARN으로_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT_THEN_EXPIRED)

        assertLogged(
            logs,
            Level.WARN,
            "Outbox one-by-one publishing ran out of time; released 2 events to PENDING " +
                "without using a retry: ids=[2, 3]"
        )
    }

    @Test
    fun 격리_회차를_시작하면_먼저_보낼_머리를_WARN으로_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.SENT, KafkaAttempt.SENT, isolated = true)

        assertLogged(
            logs,
            Level.WARN,
            "Outbox broker-side failures repeated; sending the oldest event 1 alone before the other 2 events"
        )
    }

    @Test
    fun 격리_회차에서_머리만_처음_실패하면_재시도를_쓰지_않았다고_WARN을_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.SENT, isolated = true)

        assertLogged(
            logs,
            Level.WARN,
            "Outbox event 1 failed alone while the rest published; released it without using a retry " +
                "and will charge it if it fails alone again in the next isolated round"
        )
    }

    @Test
    fun 격리_회차에서_머리만_거듭_실패하면_재시도를_쓴다고_WARN을_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.BROKER_FAILURE, KafkaAttempt.SENT, isolated = true, suspectedHeadId = 1L)

        assertLogged(
            logs,
            Level.WARN,
            "Outbox event 1 failed alone in two isolated rounds in a row while the rest published; " +
                "charging it a retry"
        )
    }

    @Test
    fun 실패한_행과_같은_키의_행을_되돌리면_INFO를_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.SENT)

        assertLogged(
            logs,
            Level.INFO,
            "Outbox held back 1 events that share a key with a failed event to keep per-key order: ids=[3]"
        )
    }

    @Test
    fun 브로커_실패로_물러나면_쉬는_시간과_원인을_WARN으로_남긴다() {
        val logs = publishFullBatch(KafkaAttempt.BROKER_FAILURE)

        assertLogged(
            logs,
            Level.WARN,
            "Outbox publishing paused for 1000ms after a broker-side failure; " +
                "events go back to PENDING without using a retry: broker down"
        )
    }

    @Test
    fun 모르는_타입의_행은_실패로_기록하지_않고_미루며_회차마다_WARN_한_줄로_묶어_남긴다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val events = (1L..7L).map { id ->
            unknownTypeEvent(id, if (id <= 5) "ShipmentDelayed" else "ShipmentLost", claimedAt.minusSeconds(60 - id))
        }
        stubClaim(*events.toTypedArray())
        stubConverterKnowingOnlyPaymentCompleted()
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureModuleLogs { publisher.publishPendingEvents() }

        events.forEach { event ->
            verify(outboxEventRepository).deferClaimedEvent(
                id = eq(event.id!!),
                pendingStatus = eq(OutboxStatus.PENDING),
                errorMessage = eq(
                    "Unknown event type: ${event.eventType}; " +
                        "deferred without using a retry because this instance has no schema for it"
                ),
                nextAttemptAt = eq(claimedAt.plusSeconds(60)),
                updatedAt = any(),
                claimedStatus = eq(OutboxStatus.RETRYING),
                claimedAt = eq(claimedAt)
            )
        }
        verify(outboxMetrics, times(7)).recordOutboxDeferred()
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyNoConversionFailureMark()
        verifyNoInteractions(kafkaTemplate)
        assertThat(logs.map { Triple(it.loggerName, it.level, it.formattedMessage) }).containsExactly(
            Triple(
                OutboxEventPublisher::class.java.name,
                Level.WARN,
                "Outbox deferred 7 events whose type this instance cannot convert, without using a retry; " +
                    "next attempt after 60000ms: types={ShipmentDelayed=5, ShipmentLost=2}, ids=[1, 2, 3, 4, 5]"
            )
        )
    }

    @Test
    fun 미룬_행이_stale_기준보다_오래됐으면_어느_인스턴스도_변환하지_못했다는_ERROR를_회차마다_한_줄_남긴다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val oldest = unknownTypeEvent(1L, "ShipmentDelayed", claimedAt.minusMinutes(20))
        val justOverdue = unknownTypeEvent(2L, "ShipmentLost", claimedAt.minusMinutes(10).minusNanos(1_000))
        val notOverdue = unknownTypeEvent(3L, "ShipmentReturned", claimedAt.minusMinutes(10))
        stubClaim(oldest, justOverdue, notOverdue)
        stubConverterKnowingOnlyPaymentCompleted()
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureModuleLogs { publisher.publishPendingEvents() }

        assertThat(logs.map { Triple(it.loggerName, it.level, it.formattedMessage) }).containsExactly(
            Triple(
                OutboxEventPublisher::class.java.name,
                Level.WARN,
                "Outbox deferred 3 events whose type this instance cannot convert, without using a retry; " +
                    "next attempt after 60000ms: types={ShipmentDelayed=1, ShipmentLost=1, ShipmentReturned=1}, ids=[1, 2, 3]"
            ),
            Triple(
                OutboxEventPublisher::class.java.name,
                Level.ERROR,
                "Outbox event types [ShipmentDelayed, ShipmentLost] have waited longer than 600000ms and " +
                    "no running instance has converted them; deploy a version that knows the type or correct " +
                    "the type name: oldest eventId=1, createdAt=${oldest.createdAt}"
            )
        )
    }

    @Test
    fun 미룸_WARN의_기다리는_시간과_ERROR의_기준은_설정을_따른다() {
        val clock = MutableClock(START)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val claimer = OutboxEventClaimer(outboxEventRepository, transactionManager, clock)
        val backoff = noJitterBackoff(clock)
        val recorder = OutboxPublishResultRecorder(outboxEventRepository, outboxMetrics).also {
            ReflectionTestUtils.setField(it, "conversionRetryWaitMs", 5_000L)
        }
        val publisher = OutboxEventPublisher(
            outboxEventRepository, avroEventConverter, transactionManager, backoff,
            OutboxPublisherStartupCheck(kafkaTemplate, claimer),
            recorder, claimer,
            OutboxClaimedEventDeliverer(
                transactionManager, backoff, recorder, claimer, OutboxKafkaSender(kafkaTemplate, claimer)
            )
        ).also { ReflectionTestUtils.setField(it, "staleThresholdMs", 30_000L) }
        val event = unknownTypeEvent(1L, "ShipmentDelayed", claimedAt.minusSeconds(31))
        stubClaim(event)
        stubConverterKnowingOnlyPaymentCompleted()
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureModuleLogs { publisher.publishPendingEvents() }

        verify(outboxEventRepository).deferClaimedEvent(
            id = eq(1L),
            pendingStatus = eq(OutboxStatus.PENDING),
            errorMessage = any(),
            nextAttemptAt = eq(claimedAt.plusSeconds(5)),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "Outbox deferred 1 events whose type this instance cannot convert, without using a retry; " +
                "next attempt after 5000ms: types={ShipmentDelayed=1}, ids=[1]",
            Level.ERROR to "Outbox event types [ShipmentDelayed] have waited longer than 30000ms and " +
                "no running instance has converted them; deploy a version that knows the type or correct " +
                "the type name: oldest eventId=1, createdAt=${event.createdAt}"
        )
    }

    @Test
    fun 미루기_직전에_다른_쪽이_다시_선점한_행은_미룬_것으로_세지도_묶음_WARN에_넣지도_않는다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = unknownTypeEvent(1L, "ShipmentDelayed", claimedAt.minusSeconds(1))
        stubClaim(event)
        stubConverterKnowingOnlyPaymentCompleted()
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(0)

        val logs = captureModuleLogs { publisher.publishPendingEvents() }

        verify(outboxMetrics, never()).recordOutboxDeferred()
        assertThat(logs.map { it.level to it.formattedMessage }).containsExactly(
            Level.WARN to "Outbox event 1 was re-claimed after claim at $claimedAt; skipped deferral"
        )
    }

    @Test
    fun 한_회차에_변환된_행과_변환에_실패한_행과_모르는_타입의_행이_섞이면_각각_보내고_재시도를_쓰고_미룬다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val converted = createOutboxEvent(id = 1L, createdAt = claimedAt.minusSeconds(3), partitionKey = "a")
        val broken = createOutboxEvent(id = 2L, createdAt = claimedAt.minusSeconds(2), partitionKey = "b")
        ReflectionTestUtils.setField(broken, "eventData", """{"broken":true}""")
        val unknown = unknownTypeEvent(3L, "ShipmentDelayed", claimedAt.minusSeconds(1))
        val avroRecord = mock<GenericRecord>()
        stubClaim(converted, broken, unknown)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenAnswer {
            val eventType = it.arguments[0] as String
            when {
                eventType != "PaymentCompleted" -> throw UnknownEventTypeException(eventType)
                (it.arguments[1] as String).contains("broken") ->
                    throw IllegalArgumentException("Missing required field: PaymentCompleted.transactionId")
                else -> avroRecord
            }
        }
        whenever(kafkaTemplate.send(eq("payment"), eq("a"), eq(avroRecord))).thenAnswer {
            CompletableFuture.completedFuture(createSendResult("payment", "a", avroRecord))
        }
        runKafkaCallbackDirectly()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenReturn(1)
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        ).thenReturn(1)
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)

        publisher.publishPendingEvents()

        verify(kafkaTemplate, times(1)).send(any<String>(), any<String>(), any())
        verify(outboxEventRepository).markClaimedEventsProcessed(
            ids = eq(listOf(1L)),
            publishedStatus = eq("PUBLISHED"),
            processedAt = any(),
            updatedAt = any(),
            claimedStatus = eq("RETRYING"),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository).markClaimedEventConversionFailed(
            id = eq(2L),
            status = eq(OutboxStatus.FAILED),
            errorMessage = eq("Missing required field: PaymentCompleted.transactionId"),
            retryCount = eq(1),
            processed = eq(false),
            processedAt = eq(null),
            nextAttemptAt = eq(claimedAt.plusSeconds(60)),
            updatedAt = eq(broken.updatedAt),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxEventRepository).deferClaimedEvent(
            id = eq(3L),
            pendingStatus = eq(OutboxStatus.PENDING),
            errorMessage = any(),
            nextAttemptAt = eq(claimedAt.plusSeconds(60)),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxMetrics, times(1)).recordOutboxPublished("payment")
        verify(outboxMetrics, times(1)).recordOutboxFailed("payment")
        verify(outboxMetrics, times(1)).recordOutboxDeferred()
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
    }

    @Test
    fun 꽉_찬_배치가_모두_미뤄지면_다음_배치를_이어서_잠근다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        stubFullBatch()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(UnknownEventTypeException("ShipmentDelayed"))
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)

        batchClaimPublisher(clock, backoff).publishPendingEvents()

        verifyLockedBatches(2)
        verifyNoInteractions(kafkaTemplate)
        verify(outboxMetrics, never()).recordOutboxFailed(any())
    }

    @Test
    fun 꽉_찬_배치가_격리_회차에서_모두_미뤄지면_다음_배치를_이어서_잠근다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        stubFullBatch()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenThrow(UnknownEventTypeException("ShipmentDelayed"))
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)
        startIsolatedRound(backoff, clock)

        batchClaimPublisher(clock, backoff).publishPendingEvents()

        verifyLockedBatches(2)
        verifyNoInteractions(kafkaTemplate)
        verify(outboxMetrics, never()).recordOutboxFailed(any())
    }

    @Test
    fun 격리_회차에서_머리가_미뤄지면_그_행을_빼고_남은_행으로_격리_회차를_이어_간다() {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        val events = stubIsolatedClaim()
        ReflectionTestUtils.setField(events[0], "eventType", "ShipmentDelayed")
        val avroRecord = mock<GenericRecord>()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenAnswer {
            val eventType = it.arguments[0] as String
            if (eventType != "PaymentCompleted") throw UnknownEventTypeException(eventType)
            avroRecord
        }
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), eq(avroRecord))).thenAnswer {
            CompletableFuture.completedFuture(createSendResult("payment", it.arguments[1] as String, avroRecord))
        }
        runKafkaCallbackDirectly()
        val published = mutableListOf<List<Long>>()
        whenever(outboxEventRepository.markClaimedEventsProcessed(any(), any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val ids = it.arguments[0] as List<Long>
            published.add(ids)
            ids.size
        }
        startIsolatedRound(backoff, clock)

        publisher.publishPendingEvents()

        verify(outboxEventRepository).deferClaimedEvent(eq(1L), any(), any(), any(), any(), any(), any())
        assertThat(published).containsExactly(listOf(2L), listOf(3L))
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verify(outboxEventRepository, never()).releaseClaimedEvents(any(), any(), any(), any(), any())
    }

    @Test
    fun 선점_조회에는_선점_부품의_시계가_주는_지금_시각을_마이크로초로_잘라_넘긴다() {
        val clock = MutableClock(START.plusNanos(987_654_321))
        val publisher = batchClaimPublisher(clock)
        whenever(outboxEventRepository.lockUnprocessedEventIds(any(), any(), any(), any(), any())).thenReturn(emptyList())

        publisher.publishPendingEvents()

        verify(outboxEventRepository).lockUnprocessedEventIds(
            status = eq("PENDING"),
            retryStatus = eq("FAILED"),
            maxRetries = eq(3),
            limit = eq(100),
            now = eq(LocalDateTime.ofInstant(START.plusNanos(987_654_000), clock.zone))
        )
    }

    @Test
    fun 복구_발행도_모르는_타입의_행은_실패로_기록하지_않고_미룬다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val event = unknownTypeEvent(1L, "ShipmentDelayed", claimedAt.minusMinutes(30))
        whenever(outboxEventRepository.findById(1L)).thenReturn(Optional.of(event))
        stubConverterKnowingOnlyPaymentCompleted()
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenReturn(1)

        val logs = captureModuleLogs { publisher.publishEvent(1L, claimedAt) }

        verify(outboxEventRepository).deferClaimedEvent(
            id = eq(1L),
            pendingStatus = eq(OutboxStatus.PENDING),
            errorMessage = any(),
            nextAttemptAt = eq(claimedAt.plusSeconds(60)),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
        verify(outboxMetrics).recordOutboxDeferred()
        verify(outboxMetrics, never()).recordOutboxFailed(any())
        verifyNoConversionFailureMark()
        verifyNoInteractions(kafkaTemplate)
        assertThat(logs.map { it.level }).containsExactly(Level.WARN, Level.ERROR)
    }

    @Test
    fun 미루기와_변환_실패_기록은_행마다_DB_트랜잭션_하나에서_하고_그동안_Kafka로_보내지_않는다() {
        val clock = MutableClock(START)
        val publisher = batchClaimPublisher(clock)
        val claimedAt = LocalDateTime.ofInstant(START, clock.zone)
        val broken = createOutboxEvent(id = 1L, createdAt = claimedAt.minusSeconds(2))
        val unknown = unknownTypeEvent(2L, "ShipmentDelayed", claimedAt.minusSeconds(1))
        stubClaim(broken, unknown)
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenAnswer {
            val eventType = it.arguments[0] as String
            if (eventType == "PaymentCompleted") throw IllegalArgumentException("bad payload")
            throw UnknownEventTypeException(eventType)
        }
        var openTransactions = 0
        val openDuringMarks = mutableListOf<Int>()
        whenever(transactionManager.getTransaction(any())).thenAnswer {
            openTransactions++
            SimpleTransactionStatus()
        }
        whenever(transactionManager.commit(any())).thenAnswer {
            openTransactions--
            null
        }
        whenever(
            outboxEventRepository.markClaimedEventConversionFailed(
                any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
            )
        ).thenAnswer {
            openDuringMarks.add(openTransactions)
            1
        }
        whenever(outboxEventRepository.deferClaimedEvent(any(), any(), any(), any(), any(), any(), any())).thenAnswer {
            openDuringMarks.add(openTransactions)
            1
        }

        publisher.publishPendingEvents()

        assertThat(openDuringMarks).containsExactly(1, 1)
        assertThat(openTransactions).isZero()
        verify(transactionManager, times(4)).getTransaction(any())
        verify(transactionManager, times(4)).commit(any())
        verifyNoInteractions(kafkaTemplate)
    }

    private fun unknownTypeEvent(id: Long, eventType: String, createdAt: LocalDateTime): OutboxEvent =
        createOutboxEvent(id = id, createdAt = createdAt, partitionKey = id.toString()).also {
            ReflectionTestUtils.setField(it, "eventType", eventType)
        }

    private fun stubConverterKnowingOnlyPaymentCompleted() {
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenAnswer {
            val eventType = it.arguments[0] as String
            if (eventType != "PaymentCompleted") throw UnknownEventTypeException(eventType)
            mock<GenericRecord>()
        }
    }

    private fun verifyNoConversionFailureMark() {
        verify(outboxEventRepository, never())
            .markClaimedEventFailed(any(), any(), anyOrNull(), any(), any(), anyOrNull(), any(), any(), any())
        verify(outboxEventRepository, never()).markClaimedEventConversionFailed(
            any(), any(), anyOrNull(), any(), any(), anyOrNull(), anyOrNull(), any(), any(), any()
        )
    }

    private fun publishFullBatch(
        vararg attempts: KafkaAttempt,
        isolated: Boolean = false,
        suspectedHeadId: Long? = null
    ): List<ILoggingEvent> {
        val clock = MutableClock(START)
        val backoff = noJitterBackoff(clock)
        val publisher = batchClaimPublisher(clock, backoff)
        stubFullBatch()
        whenever(avroEventConverter.convertJsonToAvro(any(), any())).thenReturn(mock<GenericRecord>())
        if (attempts.any { it == KafkaAttempt.SENT || it == KafkaAttempt.SENT_THEN_EXPIRED }) {
            stubSendsFailing(emptySet()) { IllegalStateException("unused") }
        }
        val kafkaTransactions = AtomicInteger()
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
            val attempt = attempts[kafkaTransactions.getAndIncrement()]
            if (attempt.expiresBefore) clock.advanceMillis(MAX_CLAIM_AGE_MS + 1)
            when (attempt) {
                KafkaAttempt.SENT, KafkaAttempt.EXPIRED_BEFORE_SEND -> callback.doInOperations(kafkaTemplate)
                KafkaAttempt.SENT_THEN_EXPIRED ->
                    callback.doInOperations(kafkaTemplate).also { clock.advanceMillis(MAX_CLAIM_AGE_MS + 1) }
                KafkaAttempt.MESSAGE_FAILURE, KafkaAttempt.MESSAGE_FAILURE_AFTER_EXPIRY ->
                    throw RecordTooLargeException("record too large")
                KafkaAttempt.BROKER_FAILURE, KafkaAttempt.BROKER_FAILURE_AFTER_EXPIRY ->
                    throw TimeoutException("broker down")
                KafkaAttempt.NO_RESULT -> null
            }
        }
        suspectedHeadId?.let { backoff.recordIsolatedHeadFailure(it) }
        if (isolated) startIsolatedRound(backoff, clock)

        val logs = captureModuleLogs { publisher.publishPendingEvents() }

        assertThat(kafkaTransactions.get()).isEqualTo(attempts.size)
        return logs
    }

    private fun stubFullBatch() {
        val ids = (1L..100L).toList()
        val now = LocalDateTime.now()
        val events = listOf("a", "b", "a").mapIndexed { index, key ->
            createOutboxEvent(id = index + 1L, createdAt = now.minusSeconds(3L - index), partitionKey = key)
        }
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(ids, emptyList())
        whenever(outboxEventRepository.claimEventsForPublish(eq(ids), any(), any(), any(), any(), any())).thenReturn(100)
        whenever(outboxEventRepository.findAllById(ids)).thenReturn(events)
    }

    private fun startIsolatedRound(backoff: OutboxBrokerBackoff, clock: MutableClock) {
        repeat(3) { backoff.recordFailure() }
        clock.advanceMillis(60_000)
    }

    private fun verifyLockedBatches(count: Int) {
        verify(outboxEventRepository, times(count)).lockUnprocessedEventIds(any(), any(), any(), any(), any())
    }

    private fun assertLogged(logs: List<ILoggingEvent>, level: Level, message: String) {
        assertThat(logs.map { Triple(it.loggerName, it.level, it.formattedMessage) })
            .contains(Triple(OutboxEventPublisher::class.java.name, level, message))
    }

    private fun captureModuleLogs(action: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger("com.hoppingmall.outbox") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list
    }

    private fun batchClaimPublisher(
        clock: Clock,
        backoff: OutboxBrokerBackoff = noJitterBackoff(clock)
    ): OutboxEventPublisher =
        OutboxEventClaimer(outboxEventRepository, transactionManager, clock).also {
            ReflectionTestUtils.setField(it, "maxClaimAgeMs", MAX_CLAIM_AGE_MS)
        }.let { claimer ->
            val recorder = OutboxPublishResultRecorder(outboxEventRepository, outboxMetrics)
            OutboxEventPublisher(
                outboxEventRepository, avroEventConverter, transactionManager, backoff,
                OutboxPublisherStartupCheck(kafkaTemplate, claimer),
                recorder, claimer,
                OutboxClaimedEventDeliverer(
                    transactionManager, backoff, recorder, claimer, OutboxKafkaSender(kafkaTemplate, claimer)
                )
            )
        }

    private fun verifySkippedAfterRead(eventId: Long) {
        verify(outboxEventRepository).findById(eventId)
        verifyNoMoreInteractions(outboxEventRepository)
        verifyNoInteractions(avroEventConverter, kafkaTemplate)
        verify(outboxMetrics, never()).recordOutboxPublished(any())
        verify(outboxMetrics, never()).recordOutboxFailed(any())
    }

    private fun verifyReleased(ids: List<Long>, claimedAt: LocalDateTime) {
        verify(outboxEventRepository).releaseClaimedEvents(
            ids = eq(ids),
            pendingStatus = eq(OutboxStatus.PENDING),
            updatedAt = any(),
            claimedStatus = eq(OutboxStatus.RETRYING),
            claimedAt = eq(claimedAt)
        )
    }

    private fun noJitterBackoff(clock: Clock) = OutboxBrokerBackoff(outboxMetrics, 1_000, 30_000, clock, NoJitter)

    private fun stubClaim(vararg events: OutboxEvent) {
        val ids = events.map { it.id!! }
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(ids)
        whenever(outboxEventRepository.claimEventsForPublish(any(), any(), any(), any(), any(), any())).thenReturn(ids.size)
        whenever(outboxEventRepository.findAllById(ids)).thenReturn(events.toList())
    }

    private fun stubIsolatedClaim(): List<OutboxEvent> {
        val now = LocalDateTime.now()
        val head = createOutboxEvent(id = 1L, createdAt = now.minusSeconds(3), partitionKey = "a")
        val other = createOutboxEvent(id = 2L, createdAt = now.minusSeconds(2), partitionKey = "b")
        val sameKeyAsHead = createOutboxEvent(id = 3L, createdAt = now.minusSeconds(1), partitionKey = "a")
        stubClaim(head, other, sameKeyAsHead)
        return listOf(head, other, sameKeyAsHead)
    }

    private fun stubSendsFailing(failingRecords: Set<Any>, failure: () -> Exception) {
        whenever(kafkaTemplate.send(eq("payment"), any<String>(), any())).thenAnswer { invocation ->
            val record = invocation.arguments[2]
            if (failingRecords.any { it === record }) {
                CompletableFuture.failedFuture<SendResult<String, Any>>(failure())
            } else {
                CompletableFuture.completedFuture(createSendResult("payment", invocation.arguments[1] as String, record))
            }
        }
    }

    private fun stubSingleClaim(event: OutboxEvent, onRefetch: () -> Unit = {}) {
        whenever(outboxEventRepository.lockUnprocessedEventIds(eq("PENDING"), eq("FAILED"), eq(3), eq(100), any())).thenReturn(listOf(1L))
        whenever(
            outboxEventRepository.claimEventsForPublish(
                ids = eq(listOf(1L)),
                nextStatus = eq("RETRYING"),
                updatedAt = any(),
                pendingStatus = eq("PENDING"),
                failedStatus = eq("FAILED"),
                maxRetries = eq(3)
            )
        ).thenReturn(1)
        whenever(outboxEventRepository.findAllById(listOf(1L))).thenAnswer {
            onRefetch()
            listOf(event)
        }
    }

    private fun runKafkaCallbackDirectly() {
        whenever(
            kafkaTemplate.executeInTransaction(any<KafkaOperations.OperationsCallback<String, Any, Any>>())
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as KafkaOperations.OperationsCallback<String, Any, Any>
            callback.doInOperations(kafkaTemplate)
        }
    }

    private fun publisherWith(dataSource: DataSource): OutboxEventPublisher =
        OutboxEventClaimer(outboxEventRepository, transactionManager, Clock.systemDefaultZone()).let { claimer ->
            val backoff = OutboxBrokerBackoff(outboxMetrics)
            val recorder = OutboxPublishResultRecorder(outboxEventRepository, outboxMetrics)
            OutboxEventPublisher(
                outboxEventRepository, avroEventConverter, transactionManager,
                backoff, OutboxPublisherStartupCheck(kafkaTemplate, claimer, dataSource),
                recorder,
                claimer,
                OutboxClaimedEventDeliverer(
                    transactionManager, backoff, recorder, claimer, OutboxKafkaSender(kafkaTemplate, claimer)
                )
            )
        }

    private fun dataSource(productName: String): DataSource {
        val metaData = mock<DatabaseMetaData>()
        whenever(metaData.databaseProductName).thenReturn(productName)
        val connection = mock<Connection>()
        whenever(connection.metaData).thenReturn(metaData)
        val dataSource = mock<DataSource>()
        whenever(dataSource.connection).thenReturn(connection)
        return dataSource
    }

    private fun captureLogs(minimum: Level, action: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(OutboxEventPublisher::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            action()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level.isGreaterOrEqual(minimum) }.map { it.formattedMessage }
    }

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
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    private enum class KafkaAttempt(val expiresBefore: Boolean = false) {
        SENT,
        SENT_THEN_EXPIRED,
        EXPIRED_BEFORE_SEND(expiresBefore = true),
        MESSAGE_FAILURE,
        MESSAGE_FAILURE_AFTER_EXPIRY(expiresBefore = true),
        BROKER_FAILURE,
        BROKER_FAILURE_AFTER_EXPIRY(expiresBefore = true),
        NO_RESULT
    }

    private object NoJitter : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextDouble(): Double = 0.0
    }

    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.systemDefault()
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
        fun advanceMillis(millis: Long) {
            now = now.plusMillis(millis)
        }
    }

    companion object {
        private const val MAX_CLAIM_AGE_MS = 1_000L
        private val START: Instant = Instant.parse("2026-11-20T00:00:00Z")
    }
}
