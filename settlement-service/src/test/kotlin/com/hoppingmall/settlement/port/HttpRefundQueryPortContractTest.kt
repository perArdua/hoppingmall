package com.hoppingmall.settlement.port

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("HTTP로 묻는 완료 환불 조회가 지키는 약속")
class HttpRefundQueryPortContractTest : RefundQueryPortContract() {

    override val port: RefundQueryPort
        get() = context.port(HttpRefundQueryAdapter::class.java, HttpSettlementQueryContext.UNREACHABLE_REFUNDS)

    override val callee: HttpQueryCallee
        get() = context.callee

    override val circuitBreakerRegistry: CircuitBreakerRegistry
        get() = context.circuitBreakerRegistry

    override fun calleeAnswers(refunds: List<RefundInfo>) = callee.answers(json(refunds))

    override fun questionsAsked(): List<PeriodQuestion> = context.periodQuestionsAsked(PATH)

    @Test
    fun 본문이_없는_답은_빈_목록이고_서킷은_성공으로_센다() {
        callee.answers("")

        assertThat(ask()).isEmpty()

        assertRecordedAsSuccess(1)
    }

    @Test
    fun 재시도는_세_번으로_설정돼_있지만_서킷의_대체_메서드가_예외를_먼저_바꿔_한_번도_다시_부르지_않는다() {
        callee.isUnreachable()

        context.assertRetryIsConfiguredButNeverFires("refund-query", port) { it.findCompletedBySellerAndPeriod(SELLER_ID, START, END) }

        assertRecordedAsFailure(1)
    }

    @Test
    fun 받는_쪽이_답하지_않고_연결을_끊으면_HTTP_클라이언트가_스스로_한_번_더_보낸다() {
        callee.hangsUp()

        assertCommunicationFails()

        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsFailure(1)
    }

    @Test
    fun 첫_연결만_끊기면_같은_호출_안에서_답을_돌려주고_서킷은_성공으로_센다() {
        callee.hangsUpOnceThenAnswers(json(REFUNDS))

        assertThat(ask()).isEqualTo(REFUNDS)

        assertThat(callee.timesAsked()).isEqualTo(2)
        assertRecordedAsSuccess(1)
    }

    @Test
    fun 답을_보내다_연결이_끊기면_통신_오류_예외이고_다시_묻지_않으며_서킷이_실패로_센다() {
        callee.breaksOffWhileAnswering()

        assertCommunicationFails()

        assertAskedOnceAndRecordedAsFailure()
    }

    private fun json(refunds: List<RefundInfo>): String = refunds.joinToString(",", "[", "]") {
        """{"id":${it.id},"refund_amount":${it.refundAmount.toPlainString()}}"""
    }

    companion object {
        private const val PATH = "/internal/api/v1/refunds/completed"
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
