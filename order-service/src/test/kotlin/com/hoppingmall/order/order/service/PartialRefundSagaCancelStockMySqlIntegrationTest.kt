package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("환불이 있는 주문을 결제 완료 사가가 취소할 때 지금의 재고 (#1405에서 정하기 전까지 그대로) MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PartialRefundSagaCancelStockMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    enum class SagaCancel { TIMEOUT, CONFIRM_REFUSED }

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 부분_환불이_끝난_주문은_예약을_통째로_돌려_환불_수량이_한_번_더_는다(cancel: SagaCancel) {
        val orderId = saveOrder(
            OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2, "rsv-b", "CLAIMED")
        )
        finishPartialRefund(orderId, PRODUCT_A, 3)

        cancelBySaga(orderId, cancel)

        assertCancelledWithStocks(orderId, stockOfA = 13, stockOfB = 10)
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 부분_환불이_끝난_주문에_예약_id가_하나도_없으면_남은_수량이_돌아오지_않는다(cancel: SagaCancel) {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2))
        finishPartialRefund(orderId, PRODUCT_A, 3)

        if (cancel == SagaCancel.TIMEOUT) cancelBySaga(orderId, cancel) else compensateFailedConfirmation(orderId)

        assertCancelledWithStocks(orderId, stockOfA = 10, stockOfB = 8)
        assertThat(restoration(orderId)).isNull()
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 부분_환불이_끝난_주문에_예약_id_없는_항목이_섞여_있으면_예약만_돌아온다(cancel: SagaCancel) {
        val orderId = saveOrder(
            OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )
        finishPartialRefund(orderId, PRODUCT_A, 3)

        cancelBySaga(orderId, cancel)

        assertCancelledWithStocks(orderId, stockOfA = 13, stockOfB = 8)
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 신청만_된_환불이_나중에_승인되면_환불_수량이_한_번_더_는다(cancel: SagaCancel) {
        val orderId = saveOrder(
            OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )
        refundRepository.save(partialRefund(orderId))

        cancelBySaga(orderId, cancel)
        assertCancelledWithStocks(orderId, stockOfA = 10, stockOfB = 10)
        productServer.increaseAsPaymentService(PRODUCT_A, 3, "refund-1-item-1")

        assertCancelledWithStocks(orderId, stockOfA = 13, stockOfB = 10)
    }

    private fun cancelBySaga(orderId: Long, cancel: SagaCancel) {
        saveUnfinishedSaga(orderId)
        when (cancel) {
            SagaCancel.TIMEOUT -> SagaTimeoutScheduler(
                sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
                paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
                stockRestorationRecorder, stockRestorationDelivery
            ).checkTimedOutSagas()
            SagaCancel.CONFIRM_REFUSED -> {
                productServer.answerNext(Answer.NOT_CONFIRMED)
                orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
            }
        }
        runStockRestorationWhenDue()
    }

    private fun compensateFailedConfirmation(orderId: Long) {
        saveUnfinishedSaga(orderId)
        orderSagaConsumer.compensateFailedConfirmation(
            "payment-completed-$TRANSACTION_ID",
            PaymentCompletedEvent(
                paymentId = PAYMENT_ID, orderId = orderId, userId = BUYER_ID, amount = BigDecimal("50000"),
                pointAmount = BigDecimal.ZERO, transactionId = TRANSACTION_ID
            )
        )
        runStockRestorationWhenDue()
    }

    private fun assertCancelledWithStocks(orderId: Long, stockOfA: Int, stockOfB: Int) {
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(listOf(productServer.stock(PRODUCT_A), productServer.stock(PRODUCT_B)))
            .`as`("주문 전 재고 %d, product가 받은 요청 %s", STOCK_BEFORE_ORDER, productServer.received)
            .containsExactly(stockOfA, stockOfB)
    }

    private fun finishPartialRefund(orderId: Long, productId: Long, quantity: Int) {
        val refund = partialRefund(orderId)
        refund.approve(BUYER_ID)
        refund.complete()
        refundRepository.save(refund)
        productServer.increaseAsPaymentService(productId, quantity, "refund-1-item-1")
    }

    private fun partialRefund(orderId: Long): Refund =
        Refund.create(
            orderId = orderId, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = 5L,
            reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
            refundAmount = BigDecimal("30000"), isFullRefund = false
        )

    private fun saveUnfinishedSaga(orderId: Long) {
        val log = SagaEventLog(
            eventId = "payment-completed-$TRANSACTION_ID",
            eventType = "PAYMENT_COMPLETED",
            orderId = orderId,
            paymentId = PAYMENT_ID,
            paymentAmount = BigDecimal("50000"),
            createdAt = LocalDateTime.now().minusMinutes(10)
        )
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        sagaEventLogRepository.save(log)
    }

    companion object {
        private const val TRANSACTION_ID = "txn-partial-refund-1"
    }
}
