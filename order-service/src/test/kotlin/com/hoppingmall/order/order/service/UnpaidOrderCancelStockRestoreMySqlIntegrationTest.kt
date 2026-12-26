package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test

@DisplayName("결제 전 주문 취소의 재고 복원 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class UnpaidOrderCancelStockRestoreMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Test
    fun 예약_취소가_반영됐지만_답을_잃은_자동_취소는_재고를_한_번만_돌린다() {
        val orderId = savePayingOrder()
        ageOrder(orderId)
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        orderTimeoutScheduler.checkTimedOutOrders()
        runSchedulerAgain(orderId)

        assertReservationCancelled()
    }

    private fun savePayingOrder(): Long =
        saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, RESERVATION_ID, "CLAIMED"))

    private fun runSchedulerAgain(orderId: Long) {
        repeat(SCHEDULER_ROUNDS) {
            ageOrder(orderId)
            orderTimeoutScheduler.checkTimedOutOrders()
        }
    }

    private fun assertReservationCancelled() {
        assertThat(productServer.reservationStatus(RESERVATION_ID))
            .`as`("스케줄러가 %d번 더 돈 다음의 예약, product가 받은 요청 %s", SCHEDULER_ROUNDS, productServer.received)
            .isEqualTo("CANCELLED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    companion object {
        private const val RESERVATION_ID = "rsv-unpaid"
        private const val SCHEDULER_ROUNDS = 3
    }
}
