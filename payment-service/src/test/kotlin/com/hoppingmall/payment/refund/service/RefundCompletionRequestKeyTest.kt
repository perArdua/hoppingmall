package com.hoppingmall.payment.refund.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.payment.grpc.GrpcInventoryCommandAdapter
import com.hoppingmall.payment.grpc.GrpcProductStatisticsAdapter
import com.hoppingmall.payment.port.CommandKind
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.ProductCommandServer
import com.hoppingmall.payment.port.ReceivedCommand
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@DisplayName("환불 완료 처리가 재고 증가·환불 통계에 요청 키를 넘겨 다시 처리돼도 product는 한 번만 반영")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class RefundCompletionRequestKeyTest {

    @Mock
    private lateinit var refundEventLogRepository: RefundEventLogRepository

    @Mock
    private lateinit var refundLocalOperationService: RefundLocalOperationService

    @Mock
    private lateinit var orderCommandPort: OrderCommandPort

    private val product = AppliedRequests()
    private val server = ProductCommandServer(product::receive)
    private lateinit var consumer: RefundCompletionConsumer

    @BeforeEach
    fun setUp() {
        consumer = RefundCompletionConsumer(
            refundEventLogRepository,
            refundLocalOperationService,
            GrpcInventoryCommandAdapter(server.inventoryStub),
            orderCommandPort,
            GrpcProductStatisticsAdapter(server.statisticsStub),
            ObjectMapper()
        )

        val log = RefundEventLog(eventId = EVENT_ID, eventType = "REFUND_COMPLETED", refundId = 747L, orderId = 100L)
        whenever(refundEventLogRepository.findByEventIdWithSteps(EVENT_ID)).thenReturn(null, log)
        whenever(refundEventLogRepository.save(any<RefundEventLog>())).thenReturn(log)
    }

    @AfterEach
    fun stopServer() = server.close()

    private fun failOnceWhenMarking(step: String) {
        val failed = AtomicBoolean(false)
        doAnswer {
            if (it.arguments[1] == step && failed.compareAndSet(false, true)) {
                throw IllegalStateException("완료 기록 저장 실패")
            }
        }.whenever(refundLocalOperationService).markStepAndSave(any(), any())
    }

    private fun message(vararg items: String): String = """
        {"eventType":"RefundCompleted","eventData":{"eventId":"$EVENT_ID","refundId":747,"orderId":100,"paymentId":200,
        "buyerId":300,"refundAmount":"15000","pointRefundAmount":"0","isFullRefund":false,"couponId":null,
        "items":[${items.joinToString(",")}]}}
    """.trimIndent()

    private fun item(productId: Long, orderItemId: Long?, productPrice: String? = null): String {
        val orderItem = orderItemId?.let { ""","orderItemId":$it""" } ?: ""
        val price = productPrice?.let { ""","productPrice":"$it"""" } ?: ""
        return """{"productId":$productId,"quantity":1,"refundPrice":"15000"$orderItem$price}"""
    }

    @Test
    fun 재고_증가가_성공한_뒤_완료_기록이_실패해_다시_처리돼도_같은_요청_키라_재고는_한_번만_늘어난다() {
        failOnceWhenMarking(RefundEventLog.inventoryItemStep(0))

        assertThatThrownBy { consumer.handleRefundCompletionEvent(message(item(101L, 9001L))) }
            .isInstanceOf(IllegalStateException::class.java)
        consumer.handleRefundCompletionEvent(message(item(101L, 9001L)))

        assertThat(product.keysFor(INVENTORY_101)).containsExactly("refund-747-item-9001", "refund-747-item-9001")
        assertThat(product.appliedCount(INVENTORY_101)).isEqualTo(1)
        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-item-9001-stat")
        assertThat(product.appliedCount(STATS_101)).isEqualTo(1)
    }

    @Test
    fun 환불_통계가_성공한_뒤_완료_기록이_실패해_다시_처리돼도_같은_요청_키라_통계는_한_번만_반영된다() {
        failOnceWhenMarking(RefundEventLog.statsItemStep(0))

        assertThatThrownBy { consumer.handleRefundCompletionEvent(message(item(101L, 9001L))) }
            .isInstanceOf(IllegalStateException::class.java)
        consumer.handleRefundCompletionEvent(message(item(101L, 9001L)))

        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-item-9001-stat", "refund-747-item-9001-stat")
        assertThat(product.appliedCount(STATS_101)).isEqualTo(1)
        assertThat(product.keysFor(INVENTORY_101)).containsExactly("refund-747-item-9001")
        assertThat(product.appliedCount(INVENTORY_101)).isEqualTo(1)
    }

    @Test
    fun 같은_상품의_주문_항목이_둘이면_항목마다_다른_요청_키로_각각_반영된다() {
        consumer.handleRefundCompletionEvent(message(item(101L, 9001L), item(101L, 9002L)))

        assertThat(product.keysFor(INVENTORY_101)).containsExactly("refund-747-item-9001", "refund-747-item-9002")
        assertThat(product.appliedCount(INVENTORY_101)).isEqualTo(2)
        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-item-9001-stat", "refund-747-item-9002-stat")
        assertThat(product.appliedCount(STATS_101)).isEqualTo(2)
    }

    @Test
    fun 주문_항목_id가_없는_예전_이벤트는_항목의_순서로_만든_요청_키로_항목마다_반영된다() {
        consumer.handleRefundCompletionEvent(message(item(101L, null), item(101L, null)))

        assertThat(product.keysFor(INVENTORY_101)).containsExactly("refund-747-line-0", "refund-747-line-1")
        assertThat(product.appliedCount(INVENTORY_101)).isEqualTo(2)
        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-line-0-stat", "refund-747-line-1-stat")
        assertThat(product.appliedCount(STATS_101)).isEqualTo(2)
    }

    @Test
    fun 주문_항목_id가_일부_항목에만_없으면_없는_항목만_순서로_만든_요청_키를_쓴다() {
        consumer.handleRefundCompletionEvent(message(item(101L, 9001L), item(101L, null)))

        assertThat(product.keysFor(INVENTORY_101)).containsExactly("refund-747-item-9001", "refund-747-line-1")
        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-item-9001-stat", "refund-747-line-1-stat")
    }

    @Test
    fun 정가와_주문_항목_id가_있는_이벤트의_통계는_항목_id로_만든_요청_키로_항목마다_반영된다() {
        consumer.handleRefundCompletionEvent(message(item(101L, 9001L, "20000"), item(101L, 9002L, "20000")))

        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-item-9001-stat", "refund-747-item-9002-stat")
        assertThat(product.appliedCount(STATS_101)).isEqualTo(2)
        assertThat(server.refunds.map { it.productPrice }).containsExactly("20000", "20000")
    }

    @Test
    fun 정가만_있고_주문_항목_id가_없는_이벤트의_통계는_순서로_만든_요청_키로_항목마다_반영된다() {
        consumer.handleRefundCompletionEvent(message(item(101L, null, "20000"), item(101L, null, "20000")))

        assertThat(product.keysFor(STATS_101)).containsExactly("refund-747-line-0-stat", "refund-747-line-1-stat")
        assertThat(product.appliedCount(STATS_101)).isEqualTo(2)
        assertThat(server.refunds.map { it.productPrice }).containsExactly("20000", "20000")
    }

    private class AppliedRequests {
        private val requests = CopyOnWriteArrayList<ReceivedCommand>()

        fun receive(command: ReceivedCommand) {
            requests.add(command)
        }

        fun keysFor(target: Pair<CommandKind, Long>): List<String?> =
            requests.filter { it.kind to it.targetId == target }.map { it.requestKey }

        fun appliedCount(target: Pair<CommandKind, Long>): Int = keysFor(target).distinct().size
    }

    companion object {
        private const val EVENT_ID = "refund-completed-812"
        private val INVENTORY_101 = CommandKind.INCREASE_STOCK to 101L
        private val STATS_101 = CommandKind.ADD_REFUND_STATS to 101L
    }
}
