package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test

@DisplayName("한 주문의 재고를 서로 다른 처리가 돌릴 때 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockRestoreAcrossEventsMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Test
    fun 스케줄러가_재고를_늘리고_답을_잃은_뒤_취소_완료_이벤트가_와도_예약_id_없는_주문의_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        givenPayment(orderId, "CANCELLED")
        ageOrder(orderId)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        orderTimeoutScheduler.checkTimedOutOrders()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        runStockRestorationWhenDue()
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 취소_실패_주문에_결제_취소와_취소_완료_이벤트가_모두_와도_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_FAILED, OrderedItem(PRODUCT_A, 3))

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))

        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 취소_요청_주문에_결제_취소와_취소_완료_이벤트가_모두_와도_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))

        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 다시_요청한_취소까지_취소_완료_이벤트가_두_건_와도_재고는_한_번만_는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))

        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-retry-1"))

        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_대기_주문이_결제_취소_이벤트로_취소되면_예약_id_없는_항목의_재고도_돌아온다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3))

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }
}
