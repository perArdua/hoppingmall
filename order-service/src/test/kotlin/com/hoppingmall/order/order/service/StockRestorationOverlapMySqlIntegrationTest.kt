package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

@DisplayName("예약만 돌리기로 한 행을 두 처리가 함께 보낼 때 재고 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockRestorationOverlapMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Test
    fun 취소한_처리의_예약_취소가_늦는_사이_스케줄러가_행을_끝내도_환불된_항목은_늘지_않는다() {
        val orderId = savePayingOrderWithRefundedItem()
        productServer.answerNext(Answer.NOT_CONFIRMED)
        productServer.holdNextAnswer().release()
        val slowCancel = productServer.holdNextAnswer()

        val saga = executor.submit { completePayment(orderId) }
        slowCancel.awaitArrival()
        assertThat(restoration(orderId)!!["status"]).isEqualTo("RSV_ONLY")
        runStockRestorationWhenDue()
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        slowCancel.release()
        saga.get(20, TimeUnit.SECONDS)

        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 느린_스케줄러가_끝나기_전에_다른_스케줄러가_같은_행을_끝내도_환불된_항목은_늘지_않는다() {
        val orderId = savePayingOrderWithRefundedItem()
        productServer.answerNext(Answer.NOT_CONFIRMED, Answer.REFUSE)
        completePayment(orderId)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("RSV_ONLY")
        resetCircuitBreakers()
        makeRestorationsDue()
        val slowCancel = productServer.holdNextAnswer()

        val slowScheduler = executor.submit { newStockRestorationScheduler().deliverDue() }
        slowCancel.awaitArrival()
        makeRestorationsDue()
        newStockRestorationScheduler().deliverDue()
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        slowCancel.release()
        slowScheduler.get(20, TimeUnit.SECONDS)

        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 이미_끝난_행은_product를_부르지_않는다() {
        val orderId = savePayingOrderWithRefundedItem()
        productServer.answerNext(Answer.NOT_CONFIRMED)
        completePayment(orderId)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        val receivedBefore = productServer.received.toList()

        stockRestorationDelivery.deliverNow(orderId)

        assertThat(productServer.received.toList()).isEqualTo(receivedBefore)
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 복원_행이_없는_주문은_product를_부르지_않는다() {
        val orderId = saveOrder(
            OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )

        stockRestorationDelivery.deliverNow(orderId)

        assertThat(productServer.received).isEmpty()
        assertThat(listOf(productServer.stock(PRODUCT_A), productServer.stock(PRODUCT_B))).containsExactly(7, 8)
    }

    private fun savePayingOrderWithRefundedItem(): Long {
        val orderId = saveOrder(
            OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )
        val refund = Refund.create(
            orderId = orderId, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = 5L,
            reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
            refundAmount = BigDecimal("20000"), isFullRefund = false
        )
        refund.approve(BUYER_ID)
        refund.complete()
        refundRepository.save(refund)
        productServer.increaseAsPaymentService(PRODUCT_B, 2, "refund-1-item-2")
        return orderId
    }

    private fun completePayment(orderId: Long) {
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, "txn-overlap-1"))
    }
}
