package com.hoppingmall.order.order.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.LocalDateTime

@DisplayName("취소된 주문의 재고 복원 행 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockRestorationMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @ParameterizedTest
    @EnumSource(OrderStatus::class, names = ["CREATED", "PAYING"])
    fun product가_닿으면_취소가_끝나기_전에_재고가_돌아오고_행이_끝난다(status: OrderStatus) {
        val orderId = saveOrder(status, OrderedItem(PRODUCT_A, 3, "rsv-1", "CLAIMED"))

        orderCommandService.cancelOrder(BUYER_ID, orderId)

        assertStockRestoredOnce(PRODUCT_A)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertThat(restoration(orderId)!!["completed_at"]).isNotNull()
    }

    @Test
    fun 결제_전_주문을_취소할_때_product가_닿지_않아도_취소되고_재고는_나중에_돌아온다() {
        val orderId = saveOrder(OrderStatus.CREATED, OrderedItem(PRODUCT_A, 3, "rsv-1", "CLAIMED"))
        productServer.stop()

        orderCommandService.cancelOrder(BUYER_ID, orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        productServer.start()
        runStockRestorationWhenDue()
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_대기_주문이_결제_취소_이벤트로_취소될_때_product가_닿지_않아도_재고는_나중에_돌아온다() {
        val orderId = saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, "rsv-1", "CLAIMED"))
        productServer.stop()

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-unpaid-1"))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("PENDING")
        productServer.start()
        runStockRestorationWhenDue()
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 예약_id가_있는_항목과_없는_항목이_섞인_주문은_둘_다_돌아온다() {
        val orderId = saveOrder(
            OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-1"), OrderedItem(PRODUCT_B, 2)
        )

        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-1"))

        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 취소_완료를_옛_인스턴스가_주문만_취소하고_멈췄으면_다시_받을_때_행을_남기고_재고를_돌린다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-1"))
        leaveCancelledByOldInstance(orderId, "cancel-1", "PAYMENT_CANCELLATION_COMPLETED")

        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-1"))

        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertThat(sagaSteps("cancel-1")).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_취소_보상을_옛_인스턴스가_주문만_취소하고_멈췄으면_다시_받을_때_행을_남기고_재고를_돌린다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3, "rsv-1"))
        leaveCancelledByOldInstance(orderId, "payment-cancelled-1", "PAYMENT_COMPENSATION")

        orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))

        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertThat(sagaSteps("payment-cancelled-1")).containsExactlyInAnyOrder("LOCAL_COMPLETED", "REMOTE_COMPLETED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 취소를_되돌리면_행도_남지_않는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))

        TransactionTemplate(transactionManager).execute { status ->
            stockRestorationRecorder.record(orderId)
            status.setRollbackOnly()
        }

        assertThat(restoration(orderId)).isNull()
    }

    @Test
    fun 트랜잭션_밖에서는_행을_남길_수_없다() {
        assertThatThrownBy { stockRestorationRecorder.record(1L) }
            .isInstanceOf(IllegalTransactionStateException::class.java)
        assertThatThrownBy { stockRestorationRecorder.recordItemsWithoutReservation(1L) }
            .isInstanceOf(IllegalTransactionStateException::class.java)
        assertThatThrownBy { stockRestorationRecorder.recordUnlessRefundCompleted(1L) }
            .isInstanceOf(IllegalTransactionStateException::class.java)
    }

    @Test
    fun 같은_주문을_두_번_남겨도_행은_하나이고_끝난_행은_그대로다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        record(orderId)
        stockRestorationDelivery.deliverNow(orderId)

        record(orderId)

        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertThat(productServer.received).hasSize(1)
    }

    @Test
    fun 처음_보내기가_실패한_행은_정한_시각_전에는_다시_보내지_않는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        record(orderId)

        stockRestorationScheduler.run()

        assertThat(productServer.received).isEmpty()
        assertThat(restoration(orderId)!!["attempts"]).isEqualTo(0)
    }

    @Test
    fun 실패할수록_다음_시도를_늦추되_60초를_넘기지_않고_끝까지_다시_보낸다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        record(orderId)
        productServer.defaultAnswer = Answer.REFUSE

        val delays = (1..6).map {
            runStockRestorationWhenDue()
            Duration.between(LocalDateTime.now(), nextAttemptAt(orderId)).toMillis()
        }
        jdbcTemplate.update("UPDATE stock_restorations SET attempts = 6400")
        runStockRestorationWhenDue()
        val delayAfterManyAttempts = Duration.between(LocalDateTime.now(), nextAttemptAt(orderId)).toMillis()
        productServer.defaultAnswer = Answer.APPLY
        runStockRestorationWhenDue()

        listOf(10_000L, 20_000L, 40_000L, 60_000L, 60_000L, 60_000L).zip(delays).forEach { (expected, actual) ->
            assertThat(actual).isBetween(expected - 5_000, expected)
        }
        assertThat(delayAfterManyAttempts).isBetween(55_000L, 60_000L)
        assertThat(restoration(orderId)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 늘_실패하는_주문이_있어도_같은_주기에_다른_주문의_재고는_돌아온다() {
        val failing = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        val healthy = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_B, 2))
        record(failing)
        record(healthy)
        productServer.answerNext(Answer.REFUSE)

        runStockRestorationWhenDue()

        assertThat(restoration(failing)!!["status"]).isEqualTo("PENDING")
        assertThat(restoration(healthy)!!["status"]).isEqualTo("DONE")
        assertStockRestoredOnce(PRODUCT_B)
    }

    @Test
    fun product가_닿지_않으면_첫_실패에서_주기를_멈추고_다음에는_다른_주문부터_보낸다() {
        val first = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        val second = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_B, 2))
        record(first)
        record(second)
        productServer.stop()

        runStockRestorationWhenDue()
        assertThat(restoration(first)!!["attempts"]).isEqualTo(1)
        assertThat(restoration(second)!!["attempts"]).isEqualTo(0)
        productServer.start()
        stockRestorationScheduler.run()

        assertThat(restoration(first)!!["status"]).isEqualTo("PENDING")
        assertThat(restoration(second)!!["status"]).isEqualTo("DONE")
    }

    @Test
    fun 재고_명령_서킷이_열려_있으면_요청을_보내지_않고_첫_행에서_주기를_멈춘다() {
        val first = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        val second = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_B, 2, "rsv-2"))
        record(first)
        record(second)
        makeRestorationsDue()
        circuitBreakerRegistry.circuitBreaker("inventory-command").transitionToForcedOpenState()

        stockRestorationScheduler.run()

        assertThat(productServer.received).isEmpty()
        assertThat(restoration(first)!!["attempts"]).isEqualTo(1)
        assertThat(restoration(second)!!["attempts"]).isEqualTo(0)
    }

    @Test
    fun 재고를_돌리는_세_요청은_모두_재고_명령_서킷을_따른다() {
        circuitBreakerRegistry.circuitBreaker("inventory-command").transitionToForcedOpenState()

        listOf<() -> Unit>(
            { inventoryCommandPort.cancelReservations(listOf("rsv-1")) },
            { inventoryCommandPort.cancelConfirmedReservations(listOf("rsv-1")) },
            { inventoryCommandPort.increaseStock(PRODUCT_A, 1, "order-1-item-1-restore") }
        ).forEach { assertThatThrownBy { it() }.isInstanceOf(CallNotPermittedException::class.java) }
    }

    @Test
    fun 때가_먼저_된_행은_나중에_남겼어도_먼저_보낸다() {
        val recordedFirst = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        val recordedLater = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_B, 2))
        record(recordedFirst)
        record(recordedLater)
        setNextAttemptAt(recordedFirst, LocalDateTime.now().minusMinutes(1))
        setNextAttemptAt(recordedLater, LocalDateTime.now().minusMinutes(2))

        stockRestorationScheduler.run()

        assertThat(productServer.received.map { it.substringBefore("/increase") }).containsExactly("/$PRODUCT_B", "/$PRODUCT_A")
    }

    @Test
    fun 다섯_번째_실패부터_경고로_남긴다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        record(orderId)
        productServer.defaultAnswer = Answer.REFUSE
        val logger = LoggerFactory.getLogger(StockRestorationScheduler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)

        try {
            repeat(5) { runStockRestorationWhenDue() }
        } finally {
            logger.detachAppender(appender)
        }

        assertThat(appender.list.map { it.level }).containsExactly(Level.INFO, Level.INFO, Level.INFO, Level.INFO, Level.WARN)
    }

    @Test
    fun 두_인스턴스가_같은_행을_봐도_한쪽만_맡는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        record(orderId)
        val seen = stockRestorationRepository.findDue(LocalDateTime.now().plusMinutes(1), 10).single()
        val next = LocalDateTime.now().plusMinutes(1)

        val first = stockRestorationRepository.claim(seen.id!!, seen.attempts, next)
        val second = stockRestorationRepository.claim(seen.id!!, seen.attempts, next)

        assertThat(listOf(first, second)).containsExactly(1, 0)
    }

    @Test
    fun 끝난_지_30일이_지난_행만_지운다() {
        val old = (1L..5L).map { finishedRow(it, daysAgo = 31) }
        val recent = finishedRow(6L, daysAgo = 29)
        val pending = 7L
        record(pending)
        jdbcTemplate.update("UPDATE stock_restorations SET created_at = ? WHERE order_id = ?", LocalDateTime.now().minusDays(90), pending)

        stockRestorationScheduler.cleanUp()

        assertThat(old.mapNotNull { restoration(it) }).isEmpty()
        assertThat(restoration(recent)).isNotNull()
        assertThat(restoration(pending)).isNotNull()
    }

    @Test
    fun 남은_행_수와_가장_오래된_행의_나이를_지표로_보여준다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, 3))
        record(orderId)
        jdbcTemplate.update("UPDATE stock_restorations SET created_at = ?", LocalDateTime.now().minusMinutes(5))

        stockRestorationScheduler.run()
        assertThat(gauge("order.stock.restoration.pending.count")).isEqualTo(1.0)
        assertThat(gauge("order.stock.restoration.oldest.age.seconds")).isBetween(299.0, 330.0)

        runStockRestorationWhenDue()
        assertThat(gauge("order.stock.restoration.pending.count")).isZero()
        assertThat(gauge("order.stock.restoration.oldest.age.seconds")).isZero()
    }

    private fun record(orderId: Long) {
        TransactionTemplate(transactionManager).executeWithoutResult { stockRestorationRecorder.record(orderId) }
    }

    private fun finishedRow(orderId: Long, daysAgo: Long): Long {
        record(orderId)
        stockRestorationRepository.complete(orderId, LocalDateTime.now().minusDays(daysAgo))
        return orderId
    }

    private fun setNextAttemptAt(orderId: Long, at: LocalDateTime) {
        jdbcTemplate.update("UPDATE stock_restorations SET next_attempt_at = ? WHERE order_id = ?", at, orderId)
    }

    private fun nextAttemptAt(orderId: Long): LocalDateTime =
        jdbcTemplate.queryForObject("SELECT next_attempt_at FROM stock_restorations WHERE order_id = ?", LocalDateTime::class.java, orderId)!!

    private fun gauge(name: String): Double = meterRegistry.get(name).gauge().value()

    private fun leaveCancelledByOldInstance(orderId: Long, eventId: String, eventType: String) {
        jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId)
        val log = SagaEventLog(eventId = eventId, eventType = eventType, orderId = orderId)
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        sagaEventLogRepository.save(log)
    }
}
