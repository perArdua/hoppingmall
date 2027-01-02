package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

@DisplayName("결제된 주문의 재고 확정을 답을 받을 때까지 다시 보내는 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockConfirmationResendMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Test
    fun product가_닿지_않아도_이벤트는_끝나고_서버를_다시_띄운_뒤에도_남은_행만으로_확정한다() {
        val orderId = payWhileProductIsDown()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(sagaSteps(EVENT_ID)).containsExactly(SagaEventLog.LOCAL_COMPLETED)

        productServer.start()
        passTime(10)
        resend()

        assertConfirmed(orderId, "rsv-a")
        passTime(3600)
        resend()
        assertThat(confirmRequests()).hasSize(1)
    }

    @Test
    fun 결제하고_10초가_지나기_전에는_다시_보내지_않는다() {
        val orderId = payWhileProductIsDown()
        productServer.start()

        passTime(3)
        resend()
        assertThat(confirmRequests()).isEmpty()

        passTime(7)
        resend()
        assertConfirmed(orderId, "rsv-a")
    }

    @Test
    fun 재고_확정을_모르는_옛_product가_먼저_떠_있어도_취소하지_않고_새_product가_뜨면_확정한다() {
        productServer.defaultAnswer = Answer.NOT_IMPLEMENTED
        val orderId = pay()
        passTime(600)
        resend()
        sagaTimeoutScheduler().checkTimedOutSagas()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CLAIMED")

        productServer.defaultAnswer = Answer.APPLY
        passTime(60)
        resend()

        assertConfirmed(orderId, "rsv-a")
    }

    @Test
    fun 결제_완료_처리와_다시_보내기가_겹쳐_두_번_확정해도_재고는_한_번만_빠진다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a", "CLAIMED"))
        val answer = productServer.holdNextAnswer()
        val consuming = executor.submit { orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID)) }
        answer.awaitArrival()

        passTime(10)
        resend()
        answer.release()
        consuming.get(20, TimeUnit.SECONDS)

        assertThat(confirmRequests()).hasSize(2)
        assertConfirmed(orderId, "rsv-a")
    }

    @Test
    fun 다시_보낸_확정이_거절되면_주문을_한_번만_취소하고_같은_이벤트가_또_와도_다시_취소하지_않는다() {
        val orderId = payWhileProductIsDown()
        productServer.start()
        productServer.answerNext(Answer.NOT_CONFIRMED)
        passTime(10)

        resend()
        passTime(3600)
        resend()
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(publishedEvents("PaymentReversalRequested")).singleElement().satisfies({ event ->
            assertThat(event).containsEntry("eventId", "reversal-$TRANSACTION_ID").containsEntry("paymentId", PAYMENT_ID)
                .containsEntry("userId", BUYER_ID).containsEntry("amount", "50000.00").containsEntry("reason", "INVENTORY_CONFIRM_FAILED")
        })
        assertThat(paymentReturns(orderId)).isEqualTo(1)
        assertThat(confirmRequests()).hasSize(1)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun product가_23시간_동안_돌아오지_않으면_주문을_한_번만_취소한다() {
        val orderId = payWhileProductIsDown()
        passTime(Duration.ofHours(22).toSeconds())
        sagaTimeoutScheduler().checkTimedOutSagas()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)

        passTime(Duration.ofHours(1).toSeconds())
        repeat(2) { sagaTimeoutScheduler().checkTimedOutSagas() }
        productServer.start()
        resend()
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(publishedEvents("PaymentReversalRequested").map { it["eventId"] }).containsExactly("timeout-$EVENT_ID")
        assertThat(paymentReturns(orderId)).isEqualTo(1)
        assertThat(confirmRequests()).isEmpty()
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 옛_인스턴스가_시간_초과로_맡아_둔_결제_완료_주문은_다시_보내지_않고_5분_뒤에_취소를_끝낸다() {
        val orderId = payWhileProductIsDown()
        productServer.start()
        jdbcTemplate.update(
            "INSERT INTO saga_event_log_steps (saga_event_log_id, step) SELECT id, ? FROM saga_event_logs", SagaEventLog.TIMEOUT_CLAIMED
        )
        passTime(360)

        resend()
        assertThat(confirmRequests()).isEmpty()
        sagaTimeoutScheduler().checkTimedOutSagas()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(publishedEvents("PaymentReversalRequested")).hasSize(1)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 두_인스턴스가_같은_행을_읽어도_하나만_맡고_보내는_동안_주문과_행을_잠그지_않는다() {
        val orderId = payWhileProductIsDown()
        productServer.start()
        passTime(10)
        val seen = sagaEventLogRepository.findByEventId(EVENT_ID)!!
        val request = productServer.holdNextRequest()

        val first = executor.submit { resend() }
        request.awaitArrival()
        val claimedAgain = sagaEventLogRepository.claimConfirmation(seen.id!!, seen.confirmAttempts, LocalDateTime.now())
        resend()
        val lockable = TransactionTemplate(transactionManager).execute {
            jdbcTemplate.queryForList("SELECT id FROM orders WHERE id = ? FOR UPDATE NOWAIT", orderId).size +
                jdbcTemplate.queryForList("SELECT id FROM saga_event_logs FOR UPDATE NOWAIT").size
        }
        request.release()
        first.get(20, TimeUnit.SECONDS)

        assertThat(claimedAgain).isZero()
        assertThat(lockable).isEqualTo(2)
        assertThat(confirmRequests()).hasSize(1)
        assertThat(attempts()).containsExactly(1)
        assertConfirmed(orderId, "rsv-a")
    }

    @Test
    fun 한_주문의_확정이_계속_실패해도_뒤의_주문은_같은_주기에_확정한다() {
        productServer.defaultAnswer = Answer.REFUSE
        val failing = pay()
        val next = pay(productId = PRODUCT_B, reservationId = "rsv-b", transactionId = "txn-resend-2")
        productServer.defaultAnswer = Answer.APPLY
        productServer.answerNext(Answer.REFUSE)
        passTime(10)

        resend()

        assertThat(orderStatus(failing)).isEqualTo(OrderStatus.PAID.name)
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CLAIMED")
        assertConfirmed(next, "rsv-b", PRODUCT_B, "payment-completed-txn-resend-2")
    }

    @Test
    fun 새_열을_모르는_인스턴스가_행을_통째로_저장해도_다시_보낸_횟수와_다음_시각은_그대로다() {
        payWhileProductIsDown()
        val readBeforeClaim = sagaEventLogRepository.findByEventId(EVENT_ID)!!
        passTime(10)
        resend()
        val claimed = resendColumns()

        readBeforeClaim.claimTimeout()
        sagaEventLogRepository.save(readBeforeClaim)

        assertThat(claimed["confirm_attempts"]).isEqualTo(1)
        assertThat(claimed["next_confirm_at"]).isNotNull()
        assertThat(resendColumns()).isEqualTo(claimed)
    }

    @Test
    fun product가_닿지_않는_동안_구매자가_취소할_수_있고_그_뒤에는_재고를_확정하지_않는다() {
        val orderId = payWhileProductIsDown()

        orderCommandService.cancelOrder(BUYER_ID, orderId)
        assertThat(publishedEvents("PaymentCancellationRequested")).hasSize(1)
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")

        productServer.start()
        passTime(60)
        resend()
        runStockRestorationWhenDue()

        assertThat(confirmRequests()).isEmpty()
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CANCELLED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 다시_보낸_확정이_닿기_전에_구매자의_취소가_끝나면_재고를_확정하지_않고_한_번만_돌린다() {
        val orderId = payWhileProductIsDown()
        productServer.start()
        passTime(10)
        val request = productServer.holdNextRequest()
        val resending = executor.submit { resend() }
        request.awaitArrival()

        orderCommandService.cancelOrder(BUYER_ID, orderId)
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))
        request.release()
        resending.get(20, TimeUnit.SECONDS)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(publishedEvents("PaymentReversalRequested")).isEmpty()
        assertStockRestoredOnce(PRODUCT_A)
    }

    private fun payWhileProductIsDown(): Long {
        productServer.stop()
        return pay()
    }

    private fun pay(productId: Long = PRODUCT_A, reservationId: String = "rsv-a", transactionId: String = TRANSACTION_ID): Long {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(productId, QUANTITY, reservationId, "CLAIMED"))
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, transactionId))
        productServer.received.clear()
        return orderId
    }

    private fun resend() {
        resetCircuitBreakers()
        LiveOrderStockConfirmation(
            sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
            TransactionTemplate(transactionManager), StockConfirmationMetrics(meterRegistry), orderSagaConsumer
        ).confirmDue()
    }

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository,
        paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
        stockRestorationRecorder, stockRestorationDelivery, paymentReturnRecorder = paymentReturnRecorder
    )

    private fun passTime(seconds: Long) {
        jdbcTemplate.update(
            "UPDATE saga_event_logs SET created_at = created_at - INTERVAL ? SECOND, next_confirm_at = next_confirm_at - INTERVAL ? SECOND",
            seconds, seconds
        )
    }

    private fun assertConfirmed(orderId: Long, reservationId: String, productId: Long = PRODUCT_A, eventId: String = EVENT_ID) {
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(sagaSteps(eventId)).containsExactlyInAnyOrder(SagaEventLog.LOCAL_COMPLETED, SagaEventLog.REMOTE_COMPLETED)
        assertThat(productServer.reservationStatus(reservationId)).isEqualTo("CONFIRMED")
        assertThat(productServer.stock(productId)).isEqualTo(STOCK_BEFORE_ORDER - QUANTITY)
        assertThat(restoration(orderId)).isNull()
        assertThat(publishedEvents("PaymentReversalRequested")).isEmpty()
    }

    private fun confirmRequests(): List<String> = productServer.received.filter { it.contains("/batch-confirm ") }

    private fun attempts(): List<Int> = jdbcTemplate.queryForList("SELECT confirm_attempts FROM saga_event_logs", Int::class.java)

    private fun resendColumns(): Map<String, Any?> =
        jdbcTemplate.queryForMap("SELECT confirm_attempts, next_confirm_at FROM saga_event_logs")

    private fun paymentReturns(orderId: Long): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payment_returns WHERE order_id = ?", Int::class.java, orderId)!!

    @Suppress("UNCHECKED_CAST")
    private fun publishedEvents(eventType: String): List<Map<String, Any?>> =
        mockingDetails(transactionalEventPublisher).invocations
            .filter { it.method.name == "publishEvent" && it.arguments[2] == eventType }
            .map { it.arguments[3] as Map<String, Any?> }

    companion object {
        private const val TRANSACTION_ID = "txn-resend-1"
        private const val EVENT_ID = "payment-completed-$TRANSACTION_ID"
        private const val QUANTITY = 3
    }
}
