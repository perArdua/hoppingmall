package com.hoppingmall.order.shipping.service

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.service.LiveOrderStockConfirmation
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("재고 확정을 기다리는 주문의 배송 시작 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ShippingStartStockConfirmationMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    enum class Entry { BY_SHIPPING, BY_SHIPPING_AS_ADMIN, BY_ORDER, BY_ORDER_AS_ADMIN }

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 재고_확정을_기다리는_주문은_판매자도_관리자도_두_입구_모두에서_배송을_시작하지_못한다(entry: Entry) {
        val orderId = savePreparingOrder()
        saveSaga(orderId)

        assertThat(codeOf { start(entry, orderId) }).isEqualTo("SHP010")

        assertState(orderId, OrderStatus.PAID, ShippingStatus.PREPARING)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 배송_시작이_먼저_주문을_잠그면_거절되고_기다리던_재고_확정이_끝난_뒤에는_시작한다(entry: Entry) {
        val orderId = savePreparingOrder()
        saveSaga(orderId)
        var code: String? = null

        val closing = TransactionTemplate(transactionManager).execute { transaction ->
            code = codeOf { start(entry, orderId) }
            transaction.setRollbackOnly()
            submitAndAwaitOrderLock("재고 확정") { stockConfirmation().confirmDue() }
        }!!
        closing.get(20, TimeUnit.SECONDS)

        assertThat(code).isEqualTo("SHP010")
        assertState(orderId, OrderStatus.PAID, ShippingStatus.PREPARING)
        assertThat(sagaSteps(eventIdOf(orderId))).contains(SagaEventLog.REMOTE_COMPLETED)
        assertThat(codeOf { start(entry, orderId) }).isNull()
        assertState(orderId, OrderStatus.SHIPPED, ShippingStatus.IN_TRANSIT)
    }

    @Test
    fun 결제_완료_행이_여러_개면_하나라도_재고_확정을_기다리는_동안_시작하지_못한다() {
        val orderId = savePreparingOrder()
        saveSaga(orderId, "first") { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
        saveSaga(orderId, "second")
        saveSaga(orderId, "third") { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }

        assertThat(codeOf { start(Entry.BY_SHIPPING, orderId) }).isEqualTo("SHP010")
    }

    @Test
    fun 시간_초과로_취소하기로_정해진_주문도_재고가_확정되지_않았다고_알려_준다() {
        val orderId = savePreparingOrder()
        saveSaga(orderId) { it.claimTimeout() }

        assertThat(codeOf { start(Entry.BY_SHIPPING, orderId) }).isEqualTo("SHP010")
    }

    private fun submitAndAwaitOrderLock(name: String, action: () -> Unit): Future<String?> {
        val enteredAt = AtomicLong()
        val pending = executor.submit(Callable {
            enteredAt.set(System.currentTimeMillis())
            codeOf(action)
        })
        awaitLockWait(pending, enteredAt, name, "orders")
        return pending
    }

    private fun start(entry: Entry, orderId: Long) {
        when (entry) {
            Entry.BY_SHIPPING -> move(SELLER_ID, orderId, ShippingStatus.IN_TRANSIT, false)
            Entry.BY_SHIPPING_AS_ADMIN -> move(ADMIN_ID, orderId, ShippingStatus.IN_TRANSIT, true)
            Entry.BY_ORDER -> shippingCommandService.updateStatusByOrderAsSeller(SELLER_ID, orderId, OrderStatus.SHIPPED)
            Entry.BY_ORDER_AS_ADMIN -> shippingCommandService.updateStatusByOrder(ADMIN_ID, orderId, OrderStatus.SHIPPED, true)
        }
    }

    private fun move(userId: Long, orderId: Long, status: ShippingStatus, isAdmin: Boolean) {
        val shippingId = jdbcTemplate.queryForObject("SELECT id FROM shippings WHERE order_id = ?", Long::class.java, orderId)!!
        shippingCommandService.updateShippingStatus(userId, shippingId, ShippingStatusUpdateRequest(status), isAdmin)
    }

    private fun codeOf(action: () -> Unit): String? =
        runCatching(action).exceptionOrNull()?.let { (it as? BusinessException)?.errorCode?.code ?: it.toString() }

    private fun stockConfirmation() = LiveOrderStockConfirmation(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
        TransactionTemplate(transactionManager), StockConfirmationMetrics(meterRegistry), orderSagaConsumer
    )

    private fun savePreparingOrder(reservationId: String? = "rsv-a"): Long {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 2, reservationId, "CLAIMED"))
        shippingRepository.saveAndFlush(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-$orderId",
                recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울"
            )
        )
        givenPayment(orderId, "SUCCESS")
        return orderId
    }

    private fun saveSaga(orderId: Long, suffix: String = "txn", change: (SagaEventLog) -> Unit = {}) {
        val saga = SagaEventLog(
            eventId = eventIdOf(orderId, suffix), eventType = "PAYMENT_COMPLETED", orderId = orderId,
            paymentId = PAYMENT_ID, paymentAmount = BigDecimal("50000"), createdAt = LocalDateTime.now().minusMinutes(10)
        )
        saga.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        change(saga)
        sagaEventLogRepository.save(saga)
    }

    private fun eventIdOf(orderId: Long, suffix: String = "txn") = "payment-completed-$suffix-$orderId"

    private fun assertState(orderId: Long, order: OrderStatus, shipping: ShippingStatus) {
        assertThat(orderStatus(orderId)).isEqualTo(order.name)
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM shippings WHERE order_id = ?", String::class.java, orderId))
            .isEqualTo(shipping.name)
    }

    companion object {
        private const val SELLER_ID = 5L
        private const val ADMIN_ID = 99L
    }
}
