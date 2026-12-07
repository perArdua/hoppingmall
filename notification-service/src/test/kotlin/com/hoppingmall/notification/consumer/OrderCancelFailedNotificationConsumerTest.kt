package com.hoppingmall.notification.consumer

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.common.event.AvroJsonDeserializer
import com.hoppingmall.notification.domain.Notification
import com.hoppingmall.notification.domain.NotificationRepository
import com.hoppingmall.notification.dto.response.NotificationResponse
import com.hoppingmall.notification.enums.NotificationType
import com.hoppingmall.notification.support.withId
import io.confluent.kafka.schemaregistry.testutil.MockSchemaRegistry
import io.confluent.kafka.serializers.KafkaAvroSerializer
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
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
import org.springframework.cache.CacheManager
import org.springframework.cache.concurrent.ConcurrentMapCache
import org.springframework.data.redis.core.RedisTemplate

@ExtendWith(MockitoExtension::class)
@DisplayName("NotificationEventConsumer 주문 취소 실패 알림 이벤트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class OrderCancelFailedNotificationConsumerTest {

    @Mock
    private lateinit var notificationRepository: NotificationRepository

    @Mock
    private lateinit var redisTemplate: RedisTemplate<String, String>

    @Mock
    private lateinit var cacheManager: CacheManager

    private val objectMapper = jacksonObjectMapper().registerModule(JavaTimeModule())

    private val savedNotifications = mutableListOf<Notification>()

    private lateinit var consumer: NotificationEventConsumer

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(notificationRepository.existsByEventId(any())).thenAnswer { invocation ->
            savedNotifications.any { it.eventId == invocation.arguments[0] }
        }
        Mockito.lenient().`when`(notificationRepository.save(any<Notification>())).thenAnswer { invocation ->
            (invocation.arguments[0] as Notification).withId(savedNotifications.size + 1L)
                .also { savedNotifications.add(it) }
        }
        Mockito.lenient().`when`(cacheManager.getCache("unread-count")).thenReturn(ConcurrentMapCache("unread-count"))
        consumer = NotificationEventConsumer(notificationRepository, redisTemplate, objectMapper, cacheManager, null)
    }

    @AfterEach
    fun tearDown() {
        MockSchemaRegistry.dropScope(SCHEMA_SCOPE)
    }

    private fun roundTrip(eventType: String, eventData: Map<String, Any>): ConsumerRecord<String, Any> {
        val record = AvroEventConverter(objectMapper)
            .convertJsonToAvro(eventType, objectMapper.writeValueAsString(eventData))
        val config = mapOf(
            "schema.registry.url" to "mock://$SCHEMA_SCOPE",
            "value.subject.name.strategy" to TopicRecordNameStrategy::class.java.name
        )
        val serializer = KafkaAvroSerializer().apply { configure(config, false) }
        val deserializer = AvroJsonDeserializer().apply { configure(config, false) }
        val value = deserializer.deserialize(KafkaTopics.NOTIFICATION, serializer.serialize(KafkaTopics.NOTIFICATION, record))!!
        return ConsumerRecord(KafkaTopics.NOTIFICATION, 0, 0, eventData["userId"].toString(), value)
    }

    private fun cancelFailedEventData(type: String) = mapOf(
        "eventType" to "OrderCancellationFailedNotificationRequested",
        "eventId" to "notif-cancel-fail-cancel-failed-evt-1",
        "userId" to 37L,
        "type" to type,
        "title" to "취소 처리에 실패했습니다",
        "content" to "주문번호 900006의 결제 취소가 실패했습니다. 고객센터로 문의해주세요. 사유: PG 응답 없음",
        "metadata" to """{"orderId":900006}"""
    )

    @Test
    fun 직렬화_경로를_거친_주문_취소_실패_알림은_ORDER_CANCEL_FAILED로_저장되고_응답에도_그대로_나간다() {
        consumer.handleNotificationEvent(
            roundTrip("OrderCancellationFailedNotificationRequested", cancelFailedEventData("ORDER_CANCEL_FAILED"))
        )

        assertThat(savedNotifications).extracting<NotificationType> { it.type }
            .containsExactly(NotificationType.ORDER_CANCEL_FAILED)
        assertThat(objectMapper.writeValueAsString(NotificationResponse.from(savedNotifications.single())))
            .contains("\"type\":\"ORDER_CANCEL_FAILED\"")
    }

    @Test
    fun 취소_실패_종류와_결제_취소_종류는_서로_다른_알림_종류다() {
        assertThat(NotificationType.valueOf("ORDER_CANCEL_FAILED")).isNotEqualTo(NotificationType.PAYMENT_CANCELLED)
        assertThat(NotificationType.ORDER_CANCEL_FAILED.name.length).isLessThanOrEqualTo(TYPE_COLUMN_LENGTH)
    }

    companion object {
        private const val SCHEMA_SCOPE = "notification-order-cancel-failed-roundtrip"
        private const val TYPE_COLUMN_LENGTH = 32
    }
}
