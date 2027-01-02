package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@DisplayName("주문을 취소하려는 처리와 다른 처리가 엇갈릴 때 주문 상태와 재고 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderStockInterleavingMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Test
    fun 확정_거절_보상이_주문을_잠그기_전에_옛_인스턴스가_배송을_시작하면_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()

        refuseConfirmationWhile(orderId) {
            jdbcTemplate.update("UPDATE orders SET status = 'SHIPPED' WHERE id = ?", orderId)
        }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.SHIPPED.name)
        assertStockHeld()
    }

    @Test
    fun 확정_거절_보상이_주문을_잠그기_전에_사용자가_취소하고_결제_취소가_실패하면_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()

        refuseConfirmationWhile(orderId) { orderCommandService.cancelOrder(BUYER_ID, orderId) }
        failPaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
    }

    @Test
    fun 확정_거절_보상이_주문을_잠그기_전에_사용자가_취소하고_결제_취소가_끝나면_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()

        refuseConfirmationWhile(orderId) { orderCommandService.cancelOrder(BUYER_ID, orderId) }
        completePaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
        assertNoReversalRequested()
    }

    @Test
    fun 확정_거절_보상이_주문을_잠그기_전에_전체_환불이_끝나면_환불_수량만_돌아온다() {
        val orderId = savePaidOrder()
        saveCompletedFullRefund(orderId)

        refuseConfirmationWhile(orderId) { finishFullRefund(orderId) }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.REFUNDED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 확정_거절_보상이_주문을_잠그기_전에_결제_취소_이벤트가_주문을_취소하면_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()

        refuseConfirmationWhile(orderId) {
            orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))
        }
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
        assertNoReversalRequested()
    }

    @Test
    fun 확정_거절_보상의_취소_트랜잭션이_되돌아가면_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)
        givenEventPublishFails()
        productServer.answerNext(Answer.NOT_CONFIRMED)

        runCatching { orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID)) }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(restoration(orderId)).isNull()
        assertStockHeld()
    }

    @Test
    fun 사가_시간_초과가_주문을_맡은_뒤_사용자가_취소하고_결제_취소가_실패하면_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()

        timeOutSagaWhile(orderId) { orderCommandService.cancelOrder(BUYER_ID, orderId) }
        failPaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
    }

    @Test
    fun 사가_시간_초과가_주문을_맡은_뒤_사용자가_취소하고_결제_취소가_끝나면_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()

        timeOutSagaWhile(orderId) { orderCommandService.cancelOrder(BUYER_ID, orderId) }
        completePaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
        assertNoReversalRequested()
    }

    @Test
    fun 사가_시간_초과가_맡아_둔_채_끝나지_않은_주문을_사용자가_취소하면_다음_주기가_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId, claimed = true)
        orderCommandService.cancelOrder(BUYER_ID, orderId)

        sagaTimeoutScheduler().checkTimedOutSagas()
        failPaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
    }

    @Test
    fun 사가_시간_초과가_주문을_맡은_뒤_결제_취소에_실패한_주문은_다음_주기에도_취소하지_않는다() {
        val orderId = savePaidOrder()

        timeOutSagaWhile(orderId) { orderCommandService.cancelOrder(BUYER_ID, orderId) }
        failPaymentCancellation(orderId)
        sagaTimeoutScheduler().checkTimedOutSagas()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
    }

    @Test
    fun 사가_시간_초과가_주문을_맡은_뒤_전체_환불이_끝나면_환불_수량만_돌아온다() {
        val orderId = savePaidOrder()
        saveCompletedFullRefund(orderId)

        timeOutSagaWhile(orderId) { finishFullRefund(orderId) }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.REFUNDED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 사가_시간_초과가_주문을_맡은_뒤에는_배송을_시작할_수_없고_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()
        saveShipping(orderId)
        var shippingFailure: Throwable? = null

        timeOutSagaWhile(orderId) { shippingFailure = runCatching { startShipping(orderId) }.exceptionOrNull() }

        assertThat(shippingFailure).isNotNull()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 사가_시간_초과가_주문을_맡은_뒤_결제_완료가_다시_와도_확정하지_않고_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()

        timeOutSagaWhile(orderId) {
            orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
        }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(productServer.received).noneMatch { it.contains("batch-confirm") }
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 사가_시간_초과의_취소_트랜잭션이_되돌아가면_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)
        givenEventPublishFails()

        sagaTimeoutScheduler().checkTimedOutSagas()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(restoration(orderId)).isNull()
        assertStockHeld()
    }

    @Test
    fun 사가_시간_초과가_주문을_취소한_뒤에_늦은_확정이_닿아도_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)
        val confirm = productServer.holdNextRequest()

        val completion = executor.submit { orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID)) }
        confirm.awaitArrival()
        sagaTimeoutScheduler().checkTimedOutSagas()
        confirm.release()
        completion.get(20, TimeUnit.SECONDS)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 확정이_반영되고_답이_오기_전에_사가_시간_초과가_주문을_취소하면_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)

        confirmWhile(orderId) { sagaTimeoutScheduler().checkTimedOutSagas() }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 취소를_요청한_주문의_결제_완료는_재고를_잡아_두고_결제_취소가_실패해도_재고가_그대로다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)
        orderCommandService.cancelOrder(BUYER_ID, orderId)

        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
        failPaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
        assertThat(productServer.reservationStatus("rsv-a")).isEqualTo("CONFIRMED")
    }

    @Test
    fun 취소를_요청한_주문의_결제_완료가_먼저_처리돼도_결제_취소가_끝나면_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)
        orderCommandService.cancelOrder(BUYER_ID, orderId)

        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
        completePaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 결제_취소에_실패한_주문의_결제_완료는_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)
        orderCommandService.cancelOrder(BUYER_ID, orderId)
        failPaymentCancellation(orderId)

        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
    }

    @Test
    fun 확정_중에_사용자가_취소하고_결제_취소가_실패하면_재고를_돌리지_않는다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)

        confirmWhile(orderId) { orderCommandService.cancelOrder(BUYER_ID, orderId) }
        failPaymentCancellation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_FAILED.name)
        assertStockHeld()
    }

    @Test
    fun 확정_중에_사용자가_취소하고_결제_취소까지_끝나면_재고는_한_번_돌아온다() {
        val orderId = savePaidOrder()
        saveUnfinishedSaga(orderId)

        confirmWhile(orderId) {
            orderCommandService.cancelOrder(BUYER_ID, orderId)
            completePaymentCancellation(orderId)
        }

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
    }

    private fun savePaidOrder(): Long =
        saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a", "CLAIMED"))

    private fun assertStockHeld() {
        assertThat(productServer.stock(PRODUCT_A))
            .`as`("취소되지 않은 주문의 재고, product가 받은 요청 %s", productServer.received)
            .isEqualTo(STOCK_BEFORE_ORDER - QUANTITY)
    }

    private fun assertNoReversalRequested() {
        verify(transactionalEventPublisher, never()).publishEvent(any(), any(), eq("PaymentReversalRequested"), any(), any(), any())
    }

    private fun refuseConfirmationWhile(orderId: Long, action: () -> Unit) {
        saveUnfinishedSaga(orderId)
        productServer.answerNext(Answer.NOT_CONFIRMED)
        val confirm = productServer.holdNextAnswer()
        val enteredAt = AtomicLong()
        val compensation = executor.submit {
            enteredAt.set(System.currentTimeMillis())
            orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
        }
        confirm.awaitArrival()

        TransactionTemplate(transactionManager).execute {
            orderRepository.lockById(orderId)
            confirm.release()
            awaitLockWait(compensation, enteredAt, "재고 확정 거절 보상", "orders")
            action()
        }
        compensation.get(20, TimeUnit.SECONDS)
    }

    private fun confirmWhile(orderId: Long, action: () -> Unit) {
        val confirm = productServer.holdNextAnswer()
        val completion = executor.submit { orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID)) }
        confirm.awaitArrival()
        action()
        confirm.release()
        completion.get(20, TimeUnit.SECONDS)
    }

    private fun timeOutSagaWhile(orderId: Long, action: () -> Unit) {
        saveUnfinishedSaga(orderId, paymentKnown = false)
        val remaining = AtomicInteger(1)
        whenever(paymentQueryPort.findByOrderIdOrThrowIfUnavailable(orderId)).thenAnswer {
            if (remaining.getAndDecrement() == 1) action()
            PaymentInfo(
                id = PAYMENT_ID, orderId = orderId, amount = BigDecimal("50000"),
                pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
            )
        }
        sagaTimeoutScheduler().checkTimedOutSagas()
    }

    private fun failPaymentCancellation(orderId: Long) {
        givenPayment(orderId, "SUCCESS")
        cancellationResultConsumer.handleCancellationResult(cancellationFailedMessage(orderId, "cancel-failed-1"))
    }

    private fun completePaymentCancellation(orderId: Long) {
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))
    }

    private fun finishFullRefund(orderId: Long) {
        productServer.increaseAsPaymentService(PRODUCT_A, QUANTITY, "refund-1-item-1")
        internalOrderCloseService.close(orderId)
    }

    private fun startShipping(orderId: Long) {
        givenPayment(orderId, "SUCCESS")
        shippingCommandService.updateStatusByOrder(SELLER_ID, orderId, OrderStatus.SHIPPED, false)
    }

    private fun saveShipping(orderId: Long) {
        shippingRepository.save(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "CJ대한통운", trackingNumber = "1234567890",
                recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울시"
            )
        )
    }

    private fun saveCompletedFullRefund(orderId: Long) {
        val refund = Refund.create(
            orderId = orderId, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = SELLER_ID,
            reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
            refundAmount = BigDecimal("30000"), isFullRefund = true
        )
        refund.approve(BUYER_ID)
        refund.complete()
        refundRepository.save(refund)
    }

    private fun givenEventPublishFails() {
        whenever(transactionalEventPublisher.publishEvent(any(), any(), any(), any(), any(), any()))
            .thenThrow(IllegalStateException("이벤트 기록 실패"))
    }

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository,
        paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
        stockRestorationRecorder, stockRestorationDelivery, paymentReturnRecorder = paymentReturnRecorder
    )

    private fun saveUnfinishedSaga(orderId: Long, claimed: Boolean = false, paymentKnown: Boolean = true) {
        val log = SagaEventLog(
            eventId = "payment-completed-$TRANSACTION_ID",
            eventType = "PAYMENT_COMPLETED",
            orderId = orderId,
            paymentId = PAYMENT_ID.takeIf { paymentKnown },
            paymentAmount = BigDecimal("50000").takeIf { paymentKnown },
            createdAt = LocalDateTime.now().minusDays(1)
        )
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        if (claimed) log.claimTimeout()
        sagaEventLogRepository.save(log)
    }

    companion object {
        private const val TRANSACTION_ID = "txn-interleaving-1"
        private const val SELLER_ID = 5L
        private const val QUANTITY = 3
    }
}
