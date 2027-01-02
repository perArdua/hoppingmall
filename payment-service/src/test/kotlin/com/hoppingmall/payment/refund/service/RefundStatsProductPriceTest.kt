package com.hoppingmall.payment.refund.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.payment.grpc.GrpcProductStatisticsAdapter
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.ProductCommandServer
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@DisplayName("환불 완료 처리가 product 환불 통계 요청에 정가를 넘김")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundStatsProductPriceTest {

    private val server = ProductCommandServer()
    private val refundEventLogRepository: RefundEventLogRepository = mock()
    private val refundLocalOperationService: RefundLocalOperationService = mock()
    private val inventoryCommandPort: InventoryCommandPort = mock()
    private val orderCommandPort: OrderCommandPort = mock()
    private lateinit var consumer: RefundCompletionConsumer

    @BeforeEach
    fun setUp() {
        consumer = RefundCompletionConsumer(
            refundEventLogRepository,
            refundLocalOperationService,
            inventoryCommandPort,
            orderCommandPort,
            GrpcProductStatisticsAdapter(server.statisticsStub),
            ObjectMapper()
        )
        val log = RefundEventLog(eventId = EVENT_ID, eventType = "REFUND_COMPLETED", refundId = 738L, orderId = 100L)
        whenever(refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)).thenReturn(null)
        whenever(refundEventLogRepository.save(any<RefundEventLog>())).thenReturn(log)
    }

    private fun message(vararg items: String): String = """
        {"eventType":"RefundCompleted","eventData":{"eventId":"$EVENT_ID","refundId":738,"orderId":100,"paymentId":200,
        "buyerId":300,"refundAmount":"45000","pointRefundAmount":"0","isFullRefund":false,"couponId":10,
        "items":[${items.joinToString(",")}]}}
    """.trimIndent()

    @AfterEach
    fun stopServer() = server.close()

    @Test
    fun 쿠폰을_쓴_주문의_환불은_실제_환불액은_amount로_정가는_product_price로_넘긴다() {
        consumer.handleRefundCompletionEvent(
            message("""{"productId":101,"quantity":2,"refundPrice":"45000","productPrice":"25000","orderItemId":9001}""")
        )

        val sent = server.refunds.single()
        assertThat(listOf(sent.productId, sent.quantity)).containsExactly(101L, 2L)
        assertThat(sent.amount).isEqualTo("45000")
        assertThat(sent.productPrice).isEqualTo("25000")
    }

    @Test
    fun 주문_항목_id가_없는_항목도_정가를_넘긴다() {
        consumer.handleRefundCompletionEvent(
            message("""{"productId":102,"quantity":1,"refundPrice":"9000","productPrice":"10000"}""")
        )

        assertThat(server.refunds.single().productPrice).isEqualTo("10000")
    }

    @Test
    fun 정가가_없거나_null인_옛_메시지는_product_price를_싣지_않는다() {
        consumer.handleRefundCompletionEvent(
            message(
                """{"productId":103,"quantity":1,"refundPrice":"9000","orderItemId":9003}""",
                """{"productId":104,"quantity":1,"refundPrice":"8000","productPrice":null}"""
            )
        )

        assertThat(server.refunds.map { it.productId to it.hasProductPrice() }).containsExactly(103L to false, 104L to false)
    }

    companion object {
        private const val EVENT_ID = "refund-completed-738"
    }
}
