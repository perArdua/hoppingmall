package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.common.event.AvroEventConverter
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.support.pendingStockRestorations
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.apache.avro.generic.GenericDatumReader
import org.apache.avro.generic.GenericDatumWriter
import org.apache.avro.generic.GenericRecord
import org.apache.avro.io.DecoderFactory
import org.apache.avro.io.EncoderFactory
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
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.util.Optional

@DisplayName("주문 취소 결과 알림의 종류")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OrderCancellationFailedNotificationTypeTest {

    @Mock
    private lateinit var orderRepository: OrderRepository

    @Mock
    private lateinit var orderItemRepository: OrderItemRepository

    @Mock
    private lateinit var sagaEventLogRepository: SagaEventLogRepository

    @Mock
    private lateinit var inventoryCommandPort: InventoryCommandPort

    @Mock
    private lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @Mock
    private lateinit var transactionTemplate: TransactionTemplate

    @Mock
    private lateinit var paymentQueryPort: PaymentQueryPort

    private val objectMapper = ObjectMapper()

    private lateinit var order: Order

    @BeforeEach
    fun setUp() {
        order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000"))
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        order.updateStatus(OrderStatus.CANCEL_REQUESTED)
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        whenever(transactionTemplate.execute(any<TransactionCallback<Any>>())).thenAnswer { invocation ->
            invocation.getArgument<TransactionCallback<Any>>(0).doInTransaction(mock())
        }
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(sagaEventLogRepository.save(any<SagaEventLog>())).thenAnswer { it.arguments[0] }
    }

    private fun consumer() = OrderCancellationResultConsumer(
        orderRepository, sagaEventLogRepository,
        mock(), StockRestorationDelivery(pendingStockRestorations(), orderItemRepository, inventoryCommandPort), transactionalEventPublisher,
        objectMapper, transactionTemplate, paymentQueryPort, paymentReturnRecorder = mock()
    )

    @Suppress("UNCHECKED_CAST")
    private fun publishedNotification(eventType: String): Map<String, Any?> {
        val captor = argumentCaptor<Any>()
        verify(transactionalEventPublisher).publishEvent(any(), any(), eq(eventType), captor.capture(), eq(KafkaTopics.NOTIFICATION), any())
        return captor.firstValue as Map<String, Any?>
    }

    private fun avroRoundTripType(eventType: String, eventData: Map<String, Any?>): String {
        val record = AvroEventConverter(objectMapper).convertJsonToAvro(eventType, objectMapper.writeValueAsString(eventData))
        val bytes = ByteArrayOutputStream().also { out ->
            val encoder = EncoderFactory.get().binaryEncoder(out, null)
            GenericDatumWriter<GenericRecord>(record.schema).write(record, encoder)
            encoder.flush()
        }.toByteArray()
        val decoded = GenericDatumReader<GenericRecord>(record.schema)
            .read(null, DecoderFactory.get().binaryDecoder(bytes, null))
        return decoded.get("type").toString()
    }

    @Test
    fun 결제_취소_실패_알림은_ORDER_CANCEL_FAILED_종류이고_알림_스키마로_직렬화된다() {
        consumer().handleCancellationResult(
            objectMapper.writeValueAsString(
                mapOf(
                    "eventType" to "PaymentCancellationFailed",
                    "eventId" to "cancel-failed-evt-1",
                    "orderId" to ORDER_ID,
                    "reason" to "PG 응답 없음"
                )
            )
        )

        val notification = publishedNotification(FAILED_NOTIFICATION)
        assertThat(order.status).isEqualTo(OrderStatus.CANCEL_FAILED)
        assertThat(notification["type"]).isEqualTo("ORDER_CANCEL_FAILED")
        assertThat(notification["title"]).isEqualTo("취소 처리에 실패했습니다")
        assertThat(avroRoundTripType(FAILED_NOTIFICATION, notification)).isEqualTo("ORDER_CANCEL_FAILED")
    }

    @Test
    fun 결제_취소_완료_때는_order가_취소_알림을_따로_내지_않는다() {
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(emptyList())

        consumer().handleCancellationResult(
            objectMapper.writeValueAsString(
                mapOf(
                    "eventType" to "PaymentCancellationCompleted",
                    "eventId" to "cancel-completed-evt-1",
                    "orderId" to ORDER_ID,
                    "paymentId" to 1L
                )
            )
        )

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), any(), any(), eq(KafkaTopics.NOTIFICATION), any())
    }

    companion object {
        private const val ORDER_ID = 100L
        private const val BUYER_ID = 10L
        private const val FAILED_NOTIFICATION = "OrderCancellationFailedNotificationRequested"
    }
}
