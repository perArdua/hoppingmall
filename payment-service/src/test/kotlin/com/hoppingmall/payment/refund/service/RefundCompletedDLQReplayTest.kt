package com.hoppingmall.payment.refund.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.KafkaTopics
import com.hoppingmall.dlq.domain.DLQMessage
import com.hoppingmall.dlq.domain.DLQStatus
import com.hoppingmall.dlq.domain.repository.DLQMessageRepository
import com.hoppingmall.dlq.publisher.DLQMessagePublisher
import com.hoppingmall.dlq.reprocess.DLQReprocessors
import com.hoppingmall.dlq.service.DLQCommandService
import com.hoppingmall.dlq.service.DLQRetryOutcome
import com.hoppingmall.payment.config.PaymentConsumerGroups
import com.hoppingmall.payment.config.PaymentDLQReprocessorConfig
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import java.util.Optional

@DisplayName("관리자가 다시 돌린 환불 완료 DLQ 메시지")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundCompletedDLQReplayTest {

    private val refundEventLogRepository: RefundEventLogRepository = mock()
    private val refundLocalOperationService: RefundLocalOperationService = mock()
    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val orderCommandPort: OrderCommandPort = mock()
    private val productStatisticsPort: ProductStatisticsPort = mock()
    private val dlqMessageRepository: DLQMessageRepository = mock()
    private val dlqMessagePublisher: DLQMessagePublisher = mock()

    private val consumer = RefundCompletionConsumer(
        refundEventLogRepository,
        refundLocalOperationService,
        inventoryCommandPort,
        orderCommandPort,
        productStatisticsPort,
        ObjectMapper()
    )

    private val dlqCommandService = DLQCommandService(
        dlqMessageRepository,
        dlqMessagePublisher,
        mock(),
        dlqReprocessors = DLQReprocessors(listOf(PaymentDLQReprocessorConfig().refundCompletionDLQReprocessor(consumer)))
    )

    @Test
    fun 이미_끝까지_처리된_환불의_FAILED_메시지를_다시_돌리면_돈과_재고와_주문은_그대로고_메시지만_PROCESSED가_된다() {
        val message = failedMessage()
        whenever(dlqMessageRepository.findById(MESSAGE_ID)).thenReturn(Optional.of(message))
        whenever(
            dlqMessageRepository.claimForRetry(MESSAGE_ID, DLQStatus.FAILED, DLQCommandService.MAX_RETRY_COUNT, DLQStatus.RETRYING)
        ).thenReturn(1)
        whenever(refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)).thenReturn(finishedLog())

        val outcome = dlqCommandService.retry(MESSAGE_ID)

        assertThat(outcome).isEqualTo(DLQRetryOutcome.SUCCEEDED)
        assertThat(message.status).isEqualTo(DLQStatus.PROCESSED)
        verifyNoInteractions(
            refundLocalOperationService,
            inventoryCommandPort,
            orderCommandPort,
            productStatisticsPort,
            dlqMessagePublisher
        )
    }

    private fun failedMessage(): DLQMessage =
        DLQMessage(
            originalTopic = KafkaTopics.REFUND_COMPLETION,
            originalPartition = 0,
            originalOffset = 1L,
            originalKey = "100",
            originalValue = """
                {"eventType":"RefundCompleted","eventId":"$EVENT_ID","refundId":747,"orderId":100,"paymentId":200,
                "buyerId":300,"refundAmount":"47000","pointRefundAmount":"0","isFullRefund":true,"couponId":77,
                "items":[{"productId":101,"quantity":1,"refundPrice":"47000","orderItemId":1}]}
            """.trimIndent(),
            exceptionMessage = "java.lang.IllegalStateException: order 일시 장애",
            errorTimestamp = 0L,
            status = DLQStatus.FAILED,
            retryCount = DLQCommandService.MAX_RETRY_COUNT,
            consumerGroup = PaymentConsumerGroups.REFUND_COMPLETION
        ).also { ReflectionTestUtils.setField(it, "id", MESSAGE_ID) }

    private fun finishedLog(): RefundEventLog =
        RefundEventLog(eventId = EVENT_ID, eventType = "REFUND_COMPLETED", refundId = 747L, orderId = 100L).apply {
            listOf(
                RefundEventLog.PAYMENT_UPDATED,
                RefundEventLog.POINTS_REFUNDED,
                RefundEventLog.COUPON_RESTORED,
                RefundEventLog.INVENTORY_RESTORED,
                RefundEventLog.STATS_UPDATED,
                RefundEventLog.ORDER_CANCELLED
            ).forEach { markStepCompleted(it) }
        }

    companion object {
        private const val MESSAGE_ID = 42L
        private const val EVENT_ID = "refund-completed-747"
    }
}
