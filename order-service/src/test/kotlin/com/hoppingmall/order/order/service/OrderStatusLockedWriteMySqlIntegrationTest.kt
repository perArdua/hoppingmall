package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("다른 트랜잭션이 먼저 쓴 주문 상태를 덮어쓰지 않는지 보는 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderStatusLockedWriteMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Test
    fun 결제_전_주문의_취소는_먼저_끝난_결제_완료를_덮어쓰지_않는다() {
        val orderId = saveOrder(OrderStatus.CREATED, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a", "CLAIMED"))

        val cancellation = whileWaitingForOrder(orderId, { orderCommandService.cancelOrder(BUYER_ID, orderId) }) {
            orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, "txn-write-1"))
        }

        assertThatThrownBy { cancellation.get(20, TimeUnit.SECONDS) }.hasCauseInstanceOf(OrderInvalidStatusException::class.java)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(restoration(orderId)).isNull()
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER - QUANTITY)
    }

    @Test
    fun 결제_전_주문의_취소는_그_사이_결제가_시작된_주문을_결제_취소_없이_취소하지_않는다() {
        val orderId = saveOrder(OrderStatus.CREATED, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a", "CLAIMED"))

        val cancellation = whileWaitingForOrder(orderId, { orderCommandService.cancelOrder(BUYER_ID, orderId) }) {
            jdbcTemplate.update("UPDATE orders SET status = 'PAYING' WHERE id = ?", orderId)
        }

        assertThatThrownBy { cancellation.get(20, TimeUnit.SECONDS) }.hasCauseInstanceOf(OrderInvalidStatusException::class.java)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAYING.name)
        assertThat(productServer.stock(PRODUCT_A)).isEqualTo(STOCK_BEFORE_ORDER - QUANTITY)
    }

    @Test
    fun 결제_취소_실패_처리는_먼저_끝난_주문_취소를_덮어쓰지_않는다() {
        val orderId = saveOrder(OrderStatus.CANCEL_REQUESTED, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a"))
        ageOrder(orderId)
        givenPayment(orderId, "SUCCESS")

        val failure = whileWaitingForOrder(
            orderId,
            { cancellationResultConsumer.handleCancellationResult(cancellationFailedMessage(orderId, "cancel-failed-1")) }
        ) {
            givenPayment(orderId, "CANCELLED")
            orderTimeoutScheduler.checkTimedOutOrders()
        }
        failure.get(20, TimeUnit.SECONDS)
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A)
        verify(transactionalEventPublisher, never())
            .publishEvent(any(), any(), eq("OrderCancellationFailedNotificationRequested"), any(), any(), any())
    }

    @Test
    fun 전체_환불의_주문_마무리는_먼저_기록된_배송_완료_시각을_지우지_않는다() {
        val orderId = saveOrder(OrderStatus.SHIPPED, OrderedItem(PRODUCT_A, QUANTITY, "rsv-a"))
        saveShippingInTransit(orderId)
        saveCompletedFullRefund(orderId)
        productServer.increaseAsPaymentService(PRODUCT_A, QUANTITY, "refund-1-item-1")

        val refund = whileWaitingForOrder(orderId, { internalOrderController.cancelOrder(orderId) }) {
            shippingCommandService.updateStatusByOrder(SELLER_ID, orderId, OrderStatus.DELIVERED, false)
        }
        refund.get(20, TimeUnit.SECONDS)

        val order = jdbcTemplate.queryForMap("SELECT status, delivered_at FROM orders WHERE id = ?", orderId)
        assertThat(order["status"]).isEqualTo(OrderStatus.REFUNDED.name)
        assertThat(order["delivered_at"]).isNotNull()
        assertStockRestoredOnce(PRODUCT_A)
    }

    private fun whileWaitingForOrder(orderId: Long, waiting: () -> Unit, first: () -> Unit): Future<*> {
        val enteredAt = AtomicLong()
        return TransactionTemplate(transactionManager).execute {
            orderRepository.lockById(orderId)
            val pending = executor.submit {
                enteredAt.set(System.currentTimeMillis())
                waiting()
            }
            awaitLockWait(pending, enteredAt, "나중에 쓰는 처리", "orders")
            first()
            pending
        }!!
    }

    private fun saveShippingInTransit(orderId: Long) {
        val shipping = Shipping.create(
            orderId = orderId, buyerId = BUYER_ID, carrierName = "CJ대한통운", trackingNumber = "1234567890",
            recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울시"
        )
        shipping.updateStatus(ShippingStatus.IN_TRANSIT)
        shippingRepository.save(shipping)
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

    companion object {
        private const val SELLER_ID = 5L
        private const val QUANTITY = 3
    }
}
