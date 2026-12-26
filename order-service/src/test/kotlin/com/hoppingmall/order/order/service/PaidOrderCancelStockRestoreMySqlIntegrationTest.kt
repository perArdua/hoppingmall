package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.web.client.ResourceAccessException

@DisplayName("결제된 주문 취소의 재고 복원이 다시 실행될 때 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaidOrderCancelStockRestoreMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Test
    fun 취소_완료_이벤트에서_답을_잃고_다시_받아도_예약_id_있는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        assertThatThrownBy { cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID)) }
            .isInstanceOf(ResourceAccessException::class.java)
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))

        assertThat(productServer.received).hasSize(2)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_취소_이벤트에서_확정_예약_취소의_답을_잃고_다시_받아도_예약_id_있는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        productServer.answerNext(Answer.APPLY, Answer.APPLY_AND_LOSE_ANSWER)

        assertThatThrownBy { orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID)) }
            .isInstanceOf(ResourceAccessException::class.java)
        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))

        assertThat(productServer.received).hasSize(4)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 시간_초과_스케줄러가_답을_잃어도_예약_id_있는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        givenPayment(orderId, "CANCELLED")
        ageOrder(orderId)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        repeat(2) { orderTimeoutScheduler.checkTimedOutOrders() }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(productServer.received).hasSize(2)
        assertStockRestoredOnce(PRODUCT_A)
    }

    companion object {
        private const val EVENT_ID = "cancel-restore-1"
    }
}
