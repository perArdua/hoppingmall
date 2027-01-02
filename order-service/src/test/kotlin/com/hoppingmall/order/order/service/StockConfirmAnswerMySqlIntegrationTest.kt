package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal

@DisplayName("재고 확정의 답에 따라 주문을 취소할지 정하는 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockConfirmAnswerMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Test
    fun 확정하지_못했다는_답을_받으면_주문을_취소하고_재고를_돌린다() {
        val orderId = savePayingOrder()
        productServer.answerNext(Answer.NOT_CONFIRMED)

        completePayment(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @ParameterizedTest
    @EnumSource(Answer::class, names = ["REFUSE", "APPLY_AND_FAIL"])
    fun 확정이_내부_오류로_끝나면_취소하지_않고_다시_받은_이벤트가_확정을_끝낸다(answer: Answer) {
        val orderId = savePayingOrder()
        productServer.answerNext(answer)

        assertThatThrownBy { completePayment(orderId) }
            .isInstanceOfSatisfying(StatusRuntimeException::class.java) { assertThat(it.status.code).isEqualTo(Status.Code.INTERNAL) }
        assertOrderKept(orderId, sagaSteps = arrayOf(SagaEventLog.LOCAL_COMPLETED))
        completePayment(orderId)

        assertOrderKept(orderId, SagaEventLog.LOCAL_COMPLETED, SagaEventLog.REMOTE_COMPLETED)
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CONFIRMED")
    }

    @Test
    fun 확정은_됐는데_답을_잃으면_취소하지_않고_확정으로_끝난다() {
        val orderId = savePayingOrder()
        productServer.answerNext(Answer.APPLY_AND_LOSE_ANSWER)

        runCatching { completePayment(orderId) }
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        completePayment(orderId)

        assertOrderKept(orderId, SagaEventLog.LOCAL_COMPLETED, SagaEventLog.REMOTE_COMPLETED)
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CONFIRMED")
    }

    @Test
    fun 서킷이_열려_확정을_보내지_못하면_취소하지_않는다() {
        val orderId = savePayingOrder()
        circuitBreakerRegistry.circuitBreaker("inventory-command").transitionToForcedOpenState()

        assertThatThrownBy { completePayment(orderId) }.isInstanceOf(CallNotPermittedException::class.java)

        assertOrderKept(orderId, sagaSteps = arrayOf(SagaEventLog.LOCAL_COMPLETED))
        assertThat(productServer.received).isEmpty()
    }

    @Test
    fun product가_닿지_않는_동안_사가_시간이_넘으면_주문을_취소하고_재고는_product가_돌아온_뒤에_돌린다() {
        val orderId = savePayingOrder()
        productServer.stop()

        assertThatThrownBy { completePayment(orderId) }
            .isInstanceOfSatisfying(StatusRuntimeException::class.java) { assertThat(it.status.code).isEqualTo(Status.Code.UNAVAILABLE) }
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        jdbcTemplate.update("UPDATE saga_event_logs SET created_at = created_at - INTERVAL 10 MINUTE WHERE order_id = ?", orderId)
        sagaTimeoutScheduler().checkTimedOutSagas()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        productServer.start()
        runStockRestorationWhenDue()
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 예약만_돌리기로_한_행은_product가_거절해도_남아_나중에_예약만_돌린다() {
        val orderId = saveOrder(
            OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2)
        )
        saveCompletedPartialRefund(orderId)
        productServer.answerNext(Answer.NOT_CONFIRMED, Answer.REFUSE, Answer.REFUSE)

        completePayment(orderId)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("RSV_ONLY")
        jdbcTemplate.update("UPDATE stock_restorations SET created_at = created_at - INTERVAL 1 MINUTE")
        runStockRestorationWhenDue()
        assertThat(restoration(orderId)!!["attempts"]).isEqualTo(1)
        assertThat(meterRegistry.get("order.stock.restoration.pending.count").gauge().value()).isEqualTo(1.0)
        assertThat(meterRegistry.get("order.stock.restoration.oldest.age.seconds").gauge().value()).isPositive()
        runStockRestorationWhenDue()

        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertThat(listOf(productServer.stock(PRODUCT_A), productServer.stock(PRODUCT_B))).containsExactly(10, 8)
    }

    private fun savePayingOrder(): Long =
        saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a", "CLAIMED"))

    private fun completePayment(orderId: Long) {
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
    }

    private fun assertOrderKept(orderId: Long, vararg sagaSteps: String) {
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(restoration(orderId)).isNull()
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER - QUANTITY)
        assertThat(sagaSteps("payment-completed-$TRANSACTION_ID")).containsExactlyInAnyOrder(*sagaSteps)
    }

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository,
        paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
        stockRestorationRecorder, stockRestorationDelivery, paymentReturnRecorder = paymentReturnRecorder
    )

    private fun saveCompletedPartialRefund(orderId: Long) {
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
        private const val TRANSACTION_ID = "txn-confirm-answer-1"
        private const val QUANTITY = 3
    }
}
