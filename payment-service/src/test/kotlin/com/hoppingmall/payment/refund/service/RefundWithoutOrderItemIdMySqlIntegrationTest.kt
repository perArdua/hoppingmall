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

@DisplayName("주문 항목 id가 없는 환불 완료 이벤트가 다시 처리될 때 재고 증가와 환불 통계 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundWithoutOrderItemIdMySqlIntegrationTest : RefundStockRestoreMySqlTestSupport() {

    @Test
    fun 주문_항목_id가_없는_옛_이벤트가_재고_증가의_답을_잃고_다시_와도_재고는_한_번만_는다() {
        val message = refundMessage(withOrderItemId = false)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        assertThatThrownBy { consumer.handleRefundCompletionEvent(message) }.isInstanceOf(ResourceAccessException::class.java)
        assertThat(refundSteps()).noneMatch { it.startsWith("INVENTORY_RESTORED") }
        consumer.handleRefundCompletionEvent(message)

        assertRefundAppliedOnce()
    }

    @Test
    fun 주문_항목_id가_없는_옛_이벤트가_환불_통계의_답을_잃고_다시_와도_통계는_한_번만_더해진다() {
        val message = refundMessage(withOrderItemId = false)
        productServer.answerNext(Answer.APPLY, Answer.APPLY, Answer.APPLY_AND_LOSE_ANSWER)

        assertThatThrownBy { consumer.handleRefundCompletionEvent(message) }.isInstanceOf(ResourceAccessException::class.java)
        assertThat(refundSteps()).contains("INVENTORY_RESTORED").noneMatch { it.startsWith("STATS_UPDATED") }
        consumer.handleRefundCompletionEvent(message)

        assertRefundAppliedOnce()
    }

    @Test
    fun 주문_항목_id가_없는_옛_이벤트가_DLQ_재처리에서_두_번째_항목에_실패하고_다시_처리돼도_항목마다_한_번만_반영된다() {
        val message = refundMessage(withOrderItemId = false)
        productServer.answerNext(Answer.APPLY, Answer.REFUSE)

        assertThatThrownBy { reprocessFromDeadLetter(message) }.isInstanceOf(HttpServerErrorException::class.java)
        val stepsAfterFailure = refundSteps()
        reprocessFromDeadLetter(message)

        assertRefundAppliedOnce("실패한 DLQ 재처리 뒤 남은 단계 $stepsAfterFailure")
    }
}
