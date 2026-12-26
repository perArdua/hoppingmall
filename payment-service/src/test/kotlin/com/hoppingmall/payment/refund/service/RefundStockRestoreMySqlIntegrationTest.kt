package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.support.ProductRefundServer.Answer
import com.hoppingmall.payment.support.RefundStockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException

@DisplayName("환불 완료 이벤트가 다시 처리될 때 재고 증가와 환불 통계 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundStockRestoreMySqlIntegrationTest : RefundStockRestoreMySqlTestSupport() {

    @Test
    fun 주문_항목_id가_있는_이벤트는_재고_증가와_환불_통계의_답을_잃고_다시_와도_한_번만_반영된다() {
        val message = refundMessage(withOrderItemId = true)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER, Answer.APPLY, Answer.APPLY, Answer.APPLY_AND_LOSE_ANSWER)

        repeat(2) {
            assertThatThrownBy { consumer.handleRefundCompletionEvent(message) }.isInstanceOf(ResourceAccessException::class.java)
        }
        consumer.handleRefundCompletionEvent(message)

        assertRefundAppliedOnce()
    }

    @Test
    fun 주문_항목_id가_없는_옛_이벤트가_두_번째_항목에서_실패하고_다시_와도_항목마다_한_번만_반영된다() {
        val message = refundMessage(withOrderItemId = false)
        productServer.answerNext(Answer.APPLY, Answer.REFUSE)

        assertThatThrownBy { consumer.handleRefundCompletionEvent(message) }.isInstanceOf(HttpServerErrorException::class.java)
        assertThat(refundSteps()).contains("INVENTORY_RESTORED:0")
        consumer.handleRefundCompletionEvent(message)

        assertRefundAppliedOnce()
    }

    @Test
    fun 주문_항목_id가_있는_이벤트는_DLQ_재처리에서_두_번째_항목에_실패하고_다시_처리돼도_항목마다_한_번만_반영된다() {
        val message = refundMessage(withOrderItemId = true)
        productServer.answerNext(Answer.APPLY, Answer.REFUSE)

        assertThatThrownBy { reprocessFromDeadLetter(message) }.isInstanceOf(HttpServerErrorException::class.java)
        reprocessFromDeadLetter(message)

        assertRefundAppliedOnce()
    }
}
