package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentCancelAnswerServer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import io.grpc.Status
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime

@DisplayName("취소된 주문의 돈을 돌려줄 때까지 결제 취소를 다시 요청하는 행 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentReturnMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Test
    fun 주문_취소가_되돌아가면_행도_남지_않는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        doThrow(IllegalStateException("이벤트 저장 실패"))
            .whenever(transactionalEventPublisher).publishEvent(any(), any(), any(), any(), any(), anyOrNull())

        assertThatThrownBy { refuseStock(orderId) }.isInstanceOf(IllegalStateException::class.java)

        assertThat(orderStatus(orderId)).isEqualTo("PAID")
        assertThat(paymentReturn(orderId)).isNull()
    }

    @Test
    fun 트랜잭션_밖에서는_행을_남길_수_없다() {
        assertThatThrownBy { paymentReturnRecorder.record(1L) }.isInstanceOf(IllegalTransactionStateException::class.java)
    }

    @Test
    fun 메시지로_보낸_요청이_끝날_시간을_주려고_1분이_지나기_전에는_보내지_않는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        paymentServer.answers(PaymentCancelAnswerServer.cancelled())
        refuseStock(orderId)

        paymentReturnScheduler.run()

        assertThat(paymentServer.received).isEmpty()
        assertThat(Duration.between(LocalDateTime.now(), nextAttemptAt(orderId)).toMillis()).isBetween(50_000L, 60_000L)

        runPaymentReturnWhenDue()

        assertThat(paymentServer.received).containsExactly(orderId)
        assertThat(paymentReturn(orderId)!!["status"]).isEqualTo("DONE")
    }

    @Test
    fun 결제_서비스가_계속_실패해도_취소될_때까지_요청하고_취소되면_더_보내지_않는다() {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a"))
        refuseStock(orderId)
        val failures = listOf(
            PaymentCancelAnswerServer.failure(Status.Code.UNAVAILABLE),
            PaymentCancelAnswerServer.failure(Status.Code.INTERNAL),
            PaymentCancelAnswerServer.pending(),
            PaymentCancelAnswerServer.notCancellable()
        )

        failures.forEach {
            paymentServer.answers(it)
            runPaymentReturnWhenDue()
            assertThat(paymentServer.received).containsExactly(orderId)
            assertThat(paymentReturn(orderId)!!["status"]).isEqualTo("PENDING")
        }
        paymentServer.answers(PaymentCancelAnswerServer.cancelled())
        repeat(2) { runPaymentReturnWhenDue() }

        assertThat(paymentServer.received).containsExactly(orderId)
        assertThat(paymentReturn(orderId)).containsEntry("status", "DONE").containsEntry("attempts", failures.size + 1)
    }

    @Test
    fun 같은_주문을_두_번_남겨도_행은_하나이고_끝난_행은_그대로다() {
        paymentServer.answers(PaymentCancelAnswerServer.cancelled())
        repeat(2) { record(1L) }
        runPaymentReturnWhenDue()

        record(1L)
        runPaymentReturnWhenDue()

        assertThat(paymentReturn(1L)!!["status"]).isEqualTo("DONE")
        assertThat(paymentServer.received).containsExactly(1L)
    }

    @Test
    fun 두_인스턴스가_같은_행을_봐도_한쪽만_맡는다() {
        record(1L)
        val seen = paymentReturnRepository.findDue(LocalDateTime.now().plusMinutes(2), 10).single()
        val next = LocalDateTime.now().plusMinutes(2)

        val first = paymentReturnRepository.claim(seen.id!!, seen.attempts, next)
        val second = paymentReturnRepository.claim(seen.id!!, seen.attempts, next)

        assertThat(listOf(first, second)).containsExactly(1, 0)
    }

    @Test
    fun 끝난_행은_보낼_시각이_지나도_보낼_행으로_찾지_않는다() {
        finishedRow(1L, daysAgo = 1)
        record(2L)

        val due = paymentReturnRepository.findDue(LocalDateTime.now().plusMinutes(2), 10)

        assertThat(due.map { it.orderId }).containsExactly(2L)
    }

    @Test
    fun 끝난_지_30일이_지난_행만_지운다() {
        val old = (1L..5L).onEach { finishedRow(it, daysAgo = 31) }
        finishedRow(6L, daysAgo = 29)
        record(7L)
        jdbcTemplate.update("UPDATE payment_returns SET created_at = ? WHERE order_id = 7", LocalDateTime.now().minusDays(90))

        paymentReturnScheduler.cleanUp()

        assertThat(old.mapNotNull { paymentReturn(it) }).isEmpty()
        assertThat(paymentReturn(6L)).isNotNull()
        assertThat(paymentReturn(7L)).isNotNull()
    }

    @Test
    fun 남은_행_수와_가장_오래된_행의_나이를_지표로_보여준다() {
        record(1L)
        jdbcTemplate.update("UPDATE payment_returns SET created_at = ?", LocalDateTime.now().minusMinutes(5))

        paymentReturnScheduler.run()
        assertThat(gauge("order.payment.return.pending.count")).isEqualTo(1.0)
        assertThat(gauge("order.payment.return.oldest.age.seconds")).isBetween(299.0, 330.0)

        paymentServer.answers(PaymentCancelAnswerServer.cancelled())
        runPaymentReturnWhenDue()
        assertThat(gauge("order.payment.return.pending.count")).isZero()
        assertThat(gauge("order.payment.return.oldest.age.seconds")).isZero()
    }

    private fun refuseStock(orderId: Long) {
        orderSagaConsumer.compensateFailedConfirmation(
            "payment-completed-txn-return",
            PaymentCompletedEvent(
                paymentId = PAYMENT_ID, orderId = orderId, userId = BUYER_ID, amount = BigDecimal("50000"), transactionId = "txn-return"
            )
        )
    }

    private fun record(orderId: Long) {
        TransactionTemplate(transactionManager).executeWithoutResult { paymentReturnRecorder.record(orderId) }
    }

    private fun finishedRow(orderId: Long, daysAgo: Long) {
        record(orderId)
        paymentReturnRepository.complete(orderId, LocalDateTime.now().minusDays(daysAgo))
    }

    private fun paymentReturn(orderId: Long): Map<String, Any?>? =
        jdbcTemplate.queryForList("SELECT * FROM payment_returns WHERE order_id = ?", orderId).singleOrNull()

    private fun nextAttemptAt(orderId: Long): LocalDateTime =
        jdbcTemplate.queryForObject("SELECT next_attempt_at FROM payment_returns WHERE order_id = ?", LocalDateTime::class.java, orderId)!!

    private fun gauge(name: String): Double = meterRegistry.get(name).gauge().value()
}
