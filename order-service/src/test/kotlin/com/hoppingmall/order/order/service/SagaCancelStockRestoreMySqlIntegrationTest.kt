package com.hoppingmall.order.order.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.order.order.domain.SagaEventLog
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
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayName("사가가 취소한 주문에서 예약 id 없는 항목의 재고 복원 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SagaCancelStockRestoreMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Test
    fun 사가_시간_초과로_취소된_주문은_예약_id_없는_항목의_재고도_돌아온다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3))
        saveUnfinishedSaga(orderId)

        sagaTimeoutScheduler().checkTimedOutSagas()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 사가_시간_초과로_취소될_때_예약_id_없는_항목의_복원이_실패하면_나중에_돌아온다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2))
        saveUnfinishedSaga(orderId)
        productServer.answerNext(Answer.APPLY, Answer.APPLY, Answer.REFUSE)

        sagaTimeoutScheduler().checkTimedOutSagas()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        runStockRestorationWhenDue()
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 재고_확정_실패로_취소된_주문은_예약_id_없는_항목의_재고도_돌아온다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2))
        productServer.answerNext(Answer.REFUSE)

        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 모든_항목에_예약_id가_있으면_커밋_전에_돌리고_행을_남기지_않는다() {
        val timedOut = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"))
        saveUnfinishedSaga(timedOut)
        val unconfirmed = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_B, 2, "rsv-b", "CLAIMED"))

        sagaTimeoutScheduler().checkTimedOutSagas()
        productServer.answerNext(Answer.REFUSE)
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(unconfirmed, "txn-unconfirmed"))

        assertThat(listOf(orderStatus(timedOut), orderStatus(unconfirmed))).containsOnly(OrderStatus.CANCELLED.name)
        assertThat(listOf(restoration(timedOut), restoration(unconfirmed))).containsOnlyNulls()
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 끝난_환불이_있는_주문은_행을_남기지_않고_경고한다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2))
        saveUnfinishedSaga(orderId)
        saveCompletedRefund(orderId)
        val logger = LoggerFactory.getLogger(StockRestorationRecorder::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)

        try {
            sagaTimeoutScheduler().checkTimedOutSagas()
        } finally {
            logger.detachAppender(appender)
        }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)).isNull()
        assertThat(productServer.received).isEmpty()
        assertThat(appender.list.map { it.level }).containsExactly(Level.WARN)
    }

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
        paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
        stockRestorationRecorder, stockRestorationDelivery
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

    private fun saveCompletedRefund(orderId: Long) {
        val refund = Refund.create(
            orderId = orderId, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = 5L,
            reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
            refundAmount = BigDecimal("30000"), isFullRefund = false
        )
        refund.approve(BUYER_ID)
        refund.complete()
        refundRepository.save(refund)
    }

    companion object {
        private const val TRANSACTION_ID = "txn-restore-1"
    }
}
