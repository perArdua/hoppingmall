package com.hoppingmall.settlement.port

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.time.Duration

@DisplayName("HTTP로 묻는 배송 완료 주문 항목 조회가 지키는 약속")
class HttpOrderItemQueryPortContractTest : OrderItemQueryPortContract() {

    override val port: OrderItemQueryPort
        get() = context.port(HttpOrderItemQueryAdapter::class.java, HttpSettlementQueryContext.UNREACHABLE_ORDER_ITEMS)

    override val callee: HttpQueryCallee
        get() = context.callee

    override val circuitBreakerRegistry: CircuitBreakerRegistry
        get() = context.circuitBreakerRegistry

    override fun calleeAnswers(items: List<OrderItemInfo>) = callee.answers(json(items))

    override fun calleeAnswersWithAmountsInSecondItem(productPrice: String?, totalPrice: String?) {
        val prices = productPrice?.let { ""","product_price":"$it"""" }.orEmpty() + totalPrice?.let { ""","total_price":"$it"""" }.orEmpty()
        val second = """{"id":12,"order_id":22,"seller_id":3,"product_id":32,"product_name":"장갑","quantity":1$prices}"""
        callee.answers("[${json(ITEMS.take(1)).removeSurrounding("[", "]")},$second]")
    }

    override fun questionsAsked(): List<PeriodQuestion> = context.periodQuestionsAsked(PATH)

    @Test
    fun 본문이_없는_답은_빈_목록이고_서킷은_성공으로_센다() {
        callee.answers("")

        assertThat(ask()).isEmpty()

        assertRecordedAsSuccess(1)
    }

    @Test
    fun 재시도는_세_번으로_설정돼_있지만_서킷의_대체_메서드가_예외를_먼저_바꿔_한_번도_다시_부르지_않는다() {
        callee.refusesConnection()

        context.assertRetryIsConfiguredButNeverFires("order-item-query", port) { it.findDeliveredItemsBySellerAndPeriod(SELLER_ID, START, END) }

        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_HTTP_클라이언트가_스스로_한_번_더_보낸다() {
        callee.closesConnectionWithoutAnswering()

        assertCommunicationFails()

        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsFailure(1)
    }

    @Test
    fun 첫_연결만_끊기면_같은_호출_안에서_답을_돌려주고_서킷은_성공으로_센다() {
        callee.closesFirstConnectionThenAnswers(json(ITEMS))

        assertThat(ask()).isEqualTo(ITEMS)

        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 답을_보내다_연결이_끊기면_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.breaksOffWhileAnswering()

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    @Test
    fun 받는_쪽_상태와_부딪힌다는_답은_요청_거절_예외이고_서킷은_세지_않는다() {
        callee.answersConflict()

        repeat(5) { assertRejected() }

        assertThat(callee.timesAsked()).isEqualTo(5)
        assertNotRecorded()
    }

    @Test
    fun 연결을_5초까지만_기다린다() {
        assertThat(connectTimeoutOf(port)).isEqualTo(Duration.ofSeconds(5))
    }

    @Test
    fun 추적_id와_사용자_id를_요청_머리말에_싣는다() {
        calleeAnswersAnything()
        MDC.put("traceId", "trace-1")
        MDC.put("globalTraceId", "global-1")
        MDC.put("userId", "10")

        try {
            ask()
        } finally {
            MDC.clear()
        }

        val request = callee.requests.single()
        assertThat(request.header("X-Trace-Id")).isEqualTo("trace-1")
        assertThat(request.header("X-Global-Trace-Id")).isEqualTo("global-1")
        assertThat(request.header("X-User-Id")).isEqualTo("10")
    }

    private fun json(items: List<OrderItemInfo>): String = items.joinToString(",", "[", "]") {
        """{"id":${it.id},"order_id":${it.orderId},"seller_id":${it.sellerId},"product_id":${it.productId},""" +
            """"product_name":"${it.productName}","product_price":${it.productPrice.toPlainString()},""" +
            """"quantity":${it.quantity},"total_price":${it.totalPrice.toPlainString()},"buyer_id":null}"""
    }

    companion object {
        private const val PATH = "/internal/api/v1/order-items/delivered"
        private lateinit var context: HttpSettlementQueryContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            context = HttpSettlementQueryContext()
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
        }
    }
}
