package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.BreakerRecord
import com.hoppingmall.order.port.CalleeOutcome
import com.hoppingmall.order.port.CalleeOutcome.Confirmed
import com.hoppingmall.order.port.CalleeOutcome.ConnectionLost
import com.hoppingmall.order.port.CalleeOutcome.Done
import com.hoppingmall.order.port.CalleeOutcome.Failed
import com.hoppingmall.order.port.CalleeOutcome.NoAnswer
import com.hoppingmall.order.port.CalleeOutcome.Refused
import com.hoppingmall.order.port.CommandKind
import com.hoppingmall.order.port.FailureKind
import com.hoppingmall.order.port.PortFailure
import com.hoppingmall.order.port.PortFailureReader
import com.hoppingmall.order.port.Refusal
import com.hoppingmall.order.port.record
import com.hoppingmall.order.support.OrderCommandCallerMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.patch
import java.math.BigDecimal
import java.time.LocalDateTime

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class StockCommandCallerContract : OrderCommandCallerMySqlTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var orderSagaConsumer: OrderSagaConsumer

    @Autowired
    private lateinit var failureReader: PortFailureReader

    enum class NotCancelled(val outcome: CalleeOutcome, val record: BreakerRecord) {
        BUSY(Refused(Refusal.BUSY), BreakerRecord()),
        INVALID_STATE(Refused(Refusal.INVALID_STATE), BreakerRecord(failed = 1)),
        FAILED(Failed, BreakerRecord(failed = 1)),
        CONNECTION_LOST(ConnectionLost, BreakerRecord(failed = 1))
    }

    @ParameterizedTest
    @EnumSource(NotCancelled::class)
    fun 구매자가_취소할_때_예약_취소가_안_돼도_구매자는_취소된_주문을_받고_뒤의_명령은_보내지_않으며_복원은_남는다(case: NotCancelled) {
        val orderId = saveOrder(OrderStatus.CREATED, "rsv-1")
        inventoryCallee.willAnswer(CommandKind.CANCEL, case.outcome)

        assertBuyerCancels(orderId)

        assertThat(commandsReceived).containsExactly(CommandKind.CANCEL)
        assertThat(inventoryBreaker.record()).isEqualTo(case.record)
        assertThat(restorationStatus(orderId)).isEqualTo("PENDING")
    }

    @Test
    fun 구매자가_취소할_때_서킷이_열려_있거나_받는_쪽에_닿지_못해도_구매자는_취소된_주문을_받고_복원은_남는다() {
        val first = saveOrder(OrderStatus.CREATED, "rsv-1")
        val second = saveOrder(OrderStatus.CREATED, "rsv-2")

        inventoryCallee.refusesConnections()
        assertBuyerCancels(first)
        inventoryCallee.forgetEverything()
        inventoryBreaker.transitionToOpenState()
        assertBuyerCancels(second)

        assertThat(inventoryCallee.received).isEmpty()
        assertThat(listOf(first, second).map { restorationStatus(it) }).containsExactly("PENDING", "PENDING")
    }

    @ParameterizedTest
    @EnumSource(NotCancelled::class)
    fun 확정된_예약_취소에서_멈추면_복원이_남고_다음_차례에_두_명령을_처음부터_다시_보내_끝낸다(case: NotCancelled) {
        val orderId = saveOrder(OrderStatus.CREATED, "rsv-1")
        inventoryCallee.willAnswer(CommandKind.CANCEL_CONFIRMED, case.outcome, Done)

        assertBuyerCancels(orderId)
        assertThat(restorationStatus(orderId)).isEqualTo("PENDING")
        deliverDue()

        assertThat(commandsReceived).containsExactly(
            CommandKind.CANCEL, CommandKind.CANCEL_CONFIRMED, CommandKind.CANCEL, CommandKind.CANCEL_CONFIRMED
        )
        assertThat(inventoryCallee.received.map { it.reservationIds }).containsOnly(listOf("rsv-1"))
        assertThat(restorationStatus(orderId)).isEqualTo("DONE")
    }

    @Test
    fun 예약_id_없는_상품은_주문_상품마다_같은_키로_재고를_늘리고_실패하면_같은_키로_다시_보낸다() {
        val orderId = saveOrder(OrderStatus.CREATED, null)
        val itemId = orderItemRepository.findByOrderId(orderId).single().id
        inventoryCallee.willAnswer(CommandKind.INCREASE, Refused(Refusal.BUSY), Done)

        assertBuyerCancels(orderId)
        deliverDue()

        assertThat(commandsReceived).containsExactly(CommandKind.INCREASE, CommandKind.INCREASE)
        assertThat(inventoryCallee.received.map { it.items.single() to it.requestKey })
            .containsOnly((PRODUCT_A to 2) to "order-$orderId-item-$itemId-restore")
        assertThat(restorationStatus(orderId)).isEqualTo("DONE")
    }

    enum class PaymentAnswer(vararg val outcomes: CalleeOutcome) {
        CANCELLED(Done),
        NO_PAYMENT(Refused(Refusal.PAYMENT_NOT_FOUND)),
        IN_PROGRESS(Refused(Refusal.PAYMENT_IN_PROGRESS)),
        NOT_CANCELLABLE(Refused(Refusal.PAYMENT_NOT_CANCELLABLE)),
        FAILED(Failed),
        CONNECTION_LOST(ConnectionLost)
    }

    @ParameterizedTest
    @EnumSource(PaymentAnswer::class)
    fun 결제_대기_주문을_취소하면_결제_취소의_답과_상관없이_한_번만_보내고_구매자는_취소된_주문을_받으며_재고도_돌린다(payment: PaymentAnswer) {
        val orderId = saveOrder(OrderStatus.PAYING, "rsv-1")
        paymentCallee.willAnswer(CommandKind.CANCEL_PAYMENT, *payment.outcomes)

        assertBuyerCancels(orderId)

        assertThat(paymentCallee.received.map { it.orderId }).containsExactly(orderId)
        assertThat(commandsReceived).containsExactly(CommandKind.CANCEL, CommandKind.CANCEL_CONFIRMED)
        assertThat(restorationStatus(orderId)).isEqualTo("DONE")
    }

    @ParameterizedTest
    @EnumSource(NotCancelled::class)
    fun 시간_초과로_취소할_때_예약_취소가_안_돼도_주문은_취소되고_복원은_다음_차례에_끝난다(case: NotCancelled) {
        val orderId = saveOrder(OrderStatus.PAYING, "rsv-1")
        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?", LocalDateTime.now().minusMinutes(20), orderId)
        inventoryCallee.willAnswer(CommandKind.CANCEL, case.outcome, Done)

        orderTimeoutScheduler.checkTimedOutOrders()

        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED")
        assertThat(commandsReceived).containsExactly(CommandKind.CANCEL)
        assertThat(restorationStatus(orderId)).isEqualTo("PENDING")
        deliverDue()
        assertThat(restorationStatus(orderId)).isEqualTo("DONE")
    }

    enum class Answered(val outcome: CalleeOutcome) {
        BUSY(Refused(Refusal.BUSY)),
        MALFORMED(Refused(Refusal.MALFORMED_REQUEST)),
        INVALID_STATE(Refused(Refusal.INVALID_STATE)),
        FAILED(Failed),
        TEMPORARILY_UNAVAILABLE(CalleeOutcome.TemporarilyUnavailable)
    }

    @ParameterizedTest
    @EnumSource(Answered::class)
    fun 복원_스케줄러는_받는_쪽이_답하며_거절하거나_실패하면_다음_주문으로_넘어간다(case: Answered) {
        val (first, second) = twoPendingRestorations()
        inventoryCallee.willAnswer(CommandKind.CANCEL, case.outcome, Done)

        deliverDue()

        assertThat(inventoryCallee.received.map { it.kind to it.reservationIds.single() }).containsExactly(
            CommandKind.CANCEL to "rsv-1", CommandKind.CANCEL to "rsv-2", CommandKind.CANCEL_CONFIRMED to "rsv-2"
        )
        assertThat(restorationStatus(first)).isEqualTo("PENDING")
        assertThat(restorationStatus(second)).isEqualTo("DONE")
    }

    enum class Unanswered(val outcome: CalleeOutcome) {
        CONNECTION_LOST(ConnectionLost),
        NO_ANSWER(NoAnswer)
    }

    @ParameterizedTest
    @EnumSource(Unanswered::class)
    fun 복원_스케줄러는_받는_쪽의_답을_받지_못하면_남은_주문을_다음_차례로_미룬다(case: Unanswered) {
        val pending = twoPendingRestorations()
        inventoryCallee.willAnswer(CommandKind.CANCEL, case.outcome, Done)

        deliverDue()

        assertThat(inventoryCallee.received.map { it.kind to it.reservationIds.single() }).containsExactly(CommandKind.CANCEL to "rsv-1")
        assertThat(pending.map { restorationStatus(it) }).containsExactly("PENDING", "PENDING")
        assertThat(pending.map { restorationAttempts(it) }).containsExactly(1, 0)
    }

    @Test
    fun 복원_스케줄러는_받는_쪽에_닿지_못하거나_서킷이_열려_있으면_첫_주문에서_멈춘다() {
        val pending = twoPendingRestorations()

        inventoryCallee.refusesConnections()
        deliverDue()
        assertThat(pending.map { restorationAttempts(it) }).containsExactly(1, 0)

        inventoryCallee.forgetEverything()
        inventoryBreaker.transitionToOpenState()
        deliverDue()
        assertThat(pending.map { restorationAttempts(it) }).containsExactly(2, 0)

        assertThat(inventoryCallee.received).isEmpty()
        assertThat(pending.map { restorationStatus(it) }).containsExactly("PENDING", "PENDING")
    }

    @Test
    fun 결제가_끝난_주문의_재고를_확정하지_못했다는_답이면_주문을_취소하고_두_취소를_보낸다() {
        val orderId = saveOrder(OrderStatus.PAYING, "rsv-1")
        inventoryCallee.willAnswer(CommandKind.CONFIRM, Confirmed(false))

        orderSagaConsumer.handlePaymentCompleted(paymentCompleted(orderId))

        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED")
        assertThat(commandsReceived).containsExactly(CommandKind.CONFIRM, CommandKind.CANCEL, CommandKind.CANCEL_CONFIRMED)
        assertThat(restorationStatus(orderId)).isEqualTo("DONE")
    }

    enum class ConfirmAnswer(val outcome: CalleeOutcome, val failure: PortFailure, val sent: Int) {
        BUSY(Refused(Refusal.BUSY), PortFailure(FailureKind.REFUSED, "INV005"), 1),
        INVALID_STATE(Refused(Refusal.INVALID_STATE), PortFailure(FailureKind.REFUSED, "C002"), 1),
        FAILED(Failed, PortFailure(FailureKind.FAILED), 1),
        NO_CONTENT(CalleeOutcome.NoContent, PortFailure(FailureKind.NO_CONTENT), 1),
        CONNECTION_LOST(ConnectionLost, PortFailure(FailureKind.UNREACHABLE), 3)
    }

    @ParameterizedTest
    @EnumSource(ConfirmAnswer::class)
    fun 재고_확정이_거절되거나_실패하면_주문을_취소하지_않고_예외를_올려_다시_받으며_다시_받으면_확정부터_이어_한다(case: ConfirmAnswer) {
        val orderId = saveOrder(OrderStatus.PAYING, "rsv-1")
        inventoryCallee.willAnswer(CommandKind.CONFIRM, case.outcome)

        val thrown = catchThrowable { orderSagaConsumer.handlePaymentCompleted(paymentCompleted(orderId)) }

        assertThat(thrown).isNotNull()
        assertThat(failureReader.read(thrown)).isEqualTo(case.failure)
        assertThat(commandsReceived).hasSize(case.sent).containsOnly(CommandKind.CONFIRM)
        assertThat(orderStatus(orderId)).isEqualTo("PAID")

        forgetEarlierCalls()
        orderSagaConsumer.handlePaymentCompleted(paymentCompleted(orderId))

        assertThat(commandsReceived).containsExactly(CommandKind.CONFIRM)
        assertThat(orderStatus(orderId)).isEqualTo("PAID")
        assertThat(restorationStatus(orderId)).isNull()
    }

    @Test
    fun 확정하는_사이에_취소된_주문의_예약_취소가_거절되면_예외를_올려_다시_받고_다시_받으면_확정_없이_두_취소를_보낸다() {
        val orderId = saveOrder(OrderStatus.PAYING, "rsv-1")
        inventoryCallee.willAnswer(
            CommandKind.CONFIRM,
            CalleeOutcome.After({ jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId) }, Confirmed(true))
        )
        inventoryCallee.willAnswer(CommandKind.CANCEL, Refused(Refusal.BUSY), Done)

        val thrown = catchThrowable { orderSagaConsumer.handlePaymentCompleted(paymentCompleted(orderId)) }
        assertThat(thrown).isNotNull()
        assertThat(failureReader.read(thrown)).isEqualTo(PortFailure(FailureKind.REFUSED, "INV005"))
        orderSagaConsumer.handlePaymentCompleted(paymentCompleted(orderId))

        assertThat(commandsReceived).containsExactly(
            CommandKind.CONFIRM, CommandKind.CANCEL, CommandKind.CANCEL, CommandKind.CANCEL_CONFIRMED
        )
    }

    private fun assertBuyerCancels(orderId: Long) {
        val result = mockMvc.patch("/api/v1/orders/$orderId/cancel") {
            header("Idempotency-Key", "cancel-$orderId")
            header("X-User-Id", BUYER_ID)
        }.andReturn()
        val body = objectMapper.readTree(result.response.contentAsByteArray)

        assertThat(result.response.status).isEqualTo(200)
        assertThat(body.path("data").path("status").textValue()).isEqualTo("CANCELLED")
        assertThat(orderStatus(orderId)).isEqualTo("CANCELLED")
    }

    private fun twoPendingRestorations(): List<Long> {
        val orders = listOf(saveOrder(OrderStatus.CREATED, "rsv-1"), saveOrder(OrderStatus.CREATED, "rsv-2"))
        inventoryCallee.willAnswer(CommandKind.CANCEL, Failed)
        orders.forEach { assertBuyerCancels(it) }
        jdbcTemplate.update("UPDATE stock_restorations SET attempts = 0")
        forgetEarlierCalls()
        return orders
    }

    private fun deliverDue() {
        jdbcTemplate.update("UPDATE stock_restorations SET next_attempt_at = '2026-01-01 00:00:00' WHERE completed_at IS NULL")
        stockRestorationScheduler.run()
    }

    private fun saveOrder(status: OrderStatus, reservationId: String?): Long {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("20000"))
        if (status != OrderStatus.CREATED) order.updateStatus(status)
        val orderId = orderRepository.save(order).id!!
        orderItemRepository.save(
            OrderItem.create(
                orderId = orderId, sellerId = SELLER_ID, productId = PRODUCT_A, productName = "상품-$PRODUCT_A",
                productPrice = BigDecimal("10000"), quantity = 2, reservationId = reservationId
            )
        )
        return orderId
    }

    private fun paymentCompleted(orderId: Long): String =
        """{"paymentId":900,"orderId":$orderId,"userId":$BUYER_ID,"amount":20000,"pointAmount":0,"transactionId":"txn-$orderId"}"""

    private fun restorationStatus(orderId: Long): String? =
        jdbcTemplate.queryForList("SELECT status FROM stock_restorations WHERE order_id = ?", String::class.java, orderId).singleOrNull()

    private fun restorationAttempts(orderId: Long): Int =
        jdbcTemplate.queryForObject("SELECT attempts FROM stock_restorations WHERE order_id = ?", Int::class.java, orderId)!!
}
