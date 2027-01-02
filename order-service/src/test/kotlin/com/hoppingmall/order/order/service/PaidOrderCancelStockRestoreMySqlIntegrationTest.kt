package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test

@DisplayName("결제된 주문 취소의 재고 복원이 다시 실행될 때 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaidOrderCancelStockRestoreMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Test
    fun 취소_완료_이벤트에서_재고_증가의_답을_잃고_다시_받아도_예약_id_없는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))
        runStockRestorationWhenDue()
        assertThat(sagaSteps(EVENT_ID)).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))

        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 취소_완료_이벤트에서_답을_잃고_다시_받아도_예약_id_있는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))
        runStockRestorationWhenDue()
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))

        assertThat(productServer.received).hasSizeGreaterThanOrEqualTo(3)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 취소_완료_이벤트에서_두_번째_항목이_실패하고_다시_받아도_첫_항목의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2))
        productServer.answerNext(Answer.APPLY, Answer.REFUSE)

        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))
        runStockRestorationWhenDue()
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, EVENT_ID))

        assertStockRestoredOnce(PRODUCT_B, PRODUCT_A)
    }

    @Test
    fun 결제_취소_이벤트에서_재고_증가의_답을_잃고_다시_받아도_예약_id_없는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3))
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))
        runStockRestorationWhenDue()
        assertThat(sagaSteps(EVENT_ID)).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))

        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_취소_이벤트에서_확정_예약_취소의_답을_잃고_다시_받아도_예약_id_있는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        productServer.answerNext(Answer.APPLY, Answer.APPLY_AND_LOSE_ANSWER)

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))
        runStockRestorationWhenDue()
        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))

        assertThat(productServer.received).hasSizeGreaterThanOrEqualTo(3)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_취소_이벤트에서_두_번째_항목이_실패하고_다시_받아도_첫_항목의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2))
        productServer.answerNext(Answer.APPLY, Answer.REFUSE)

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))
        runStockRestorationWhenDue()
        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, EVENT_ID))

        assertStockRestoredOnce(PRODUCT_B, PRODUCT_A)
    }

    @Test
    fun 시간_초과_스케줄러에서_두_번째_항목이_실패해도_다음_주기까지_첫_항목의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2))
        givenPayment(orderId, "CANCELLED")
        ageOrder(orderId)
        productServer.answerNext(Answer.APPLY, Answer.REFUSE)

        orderTimeoutScheduler.checkTimedOutOrders()
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER)
        runStockRestorationWhenDue()
        orderTimeoutScheduler.checkTimedOutOrders()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_B, PRODUCT_A)
    }

    @Test
    fun 시간_초과_스케줄러가_주기마다_답을_잃어도_예약_id_없는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        givenPayment(orderId, "CANCELLED")
        ageOrder(orderId)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER, Answer.APPLY_AND_LOSE_ANSWER)

        repeat(3) {
            orderTimeoutScheduler.checkTimedOutOrders()
            runStockRestorationWhenDue()
        }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 시간_초과_스케줄러가_답을_잃어도_예약_id_있는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-paid"))
        givenPayment(orderId, "CANCELLED")
        ageOrder(orderId)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        repeat(2) {
            orderTimeoutScheduler.checkTimedOutOrders()
            runStockRestorationWhenDue()
        }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(productServer.received).hasSizeGreaterThanOrEqualTo(3)
        assertStockRestoredOnce(PRODUCT_A)
    }

    companion object {
        private const val EVENT_ID = "cancel-restore-1"
    }
}
