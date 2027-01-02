package com.hoppingmall.settlement.port

import com.hoppingmall.order.grpc.CompletedRefundListResponse
import com.hoppingmall.order.grpc.CompletedRefundResponse
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName

@DisplayName("애플리케이션이 만든 gRPC 채널로 묻는 완료 환불 조회가 지키는 약속")
class GrpcRefundQueryPortContractTest : RefundQueryPortContract() {

    override val port: RefundQueryPort
        get() = context.refunds()

    override val callee: GrpcQueryCallee
        get() = context.callee

    override val circuitBreakerRegistry: CircuitBreakerRegistry
        get() = context.circuitBreakerRegistry

    override fun calleeAnswers(refunds: List<RefundInfo>) = answersMessages(refunds.map(::message))

    override fun calleeAnswersWithAmountInSecondRefund(refundAmount: String?) {
        val second = message(REFUNDS[1]).toBuilder().clearRefundAmount()
        refundAmount?.let(second::setRefundAmount)
        answersMessages(listOf(message(REFUNDS[0]), second.build()))
    }

    override fun calleeAnswersWithReturnShippingFeeInSecondRefund(returnShippingFee: String?) {
        val second = message(REFUNDS[1]).toBuilder().clearReturnShippingFee()
        returnShippingFee?.let(second::setReturnShippingFee)
        answersMessages(listOf(message(REFUNDS[0]), second.build()))
    }

    override fun questionsAsked(): List<PeriodQuestion> = context.periodQuestionsAsked("FindCompletedRefundsBySellerAndPeriod")

    private fun answersMessages(refunds: List<CompletedRefundResponse>) =
        callee.answers(CompletedRefundListResponse.newBuilder().addAllRefunds(refunds).build().toByteArray())

    private fun message(refund: RefundInfo): CompletedRefundResponse = CompletedRefundResponse.newBuilder()
        .setRefundId(refund.id)
        .setRefundAmount(refund.refundAmount.subtract(refund.returnShippingFee).toPlainString())
        .setReturnShippingFee(refund.returnShippingFee.toPlainString())
        .build()

    companion object {
        private lateinit var context: GrpcSettlementQueryContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            context = GrpcSettlementQueryContext()
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
        }
    }
}
