package com.hoppingmall.order.shipping.service

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.service.LiveOrderStockConfirmation
import com.hoppingmall.order.order.service.StockConfirmationWindow
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.ProductStockServer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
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

    @Autowired
    private lateinit var stockConfirmationWindow: StockConfirmationWindow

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

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 재고_확정이_먼저_주문을_잠그면_기다리던_배송_시작은_확정을_보고_시작한다(entry: Entry) {
        val orderId = savePreparingOrder()
        saveSaga(orderId)

        val starting = TransactionTemplate(transactionManager).execute {
            stockConfirmation().confirmDue()
            submitAndAwaitOrderLock("배송 시작") { start(entry, orderId) }
        }!!

        assertThat(starting.get(20, TimeUnit.SECONDS)).isNull()
        assertState(orderId, OrderStatus.SHIPPED, ShippingStatus.IN_TRANSIT)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 확정이_거절돼_취소하는_중이면_기다리던_배송_시작은_취소된_배송이라_거절된다(entry: Entry) {
        val orderId = savePreparingOrder()
        saveSaga(orderId)
        var starting: Future<String?>? = null
        doAnswer {
            starting = submitAndAwaitOrderLock("배송 시작") { start(entry, orderId) }
        }.whenever(transactionalEventPublisher).publishEvent(any(), any(), eq("PaymentReversalRequested"), any(), any(), anyOrNull())
        productServer.answerNext(ProductStockServer.Answer.NOT_CONFIRMED)

        stockConfirmation().confirmDue()

        assertThat(starting!!.get(20, TimeUnit.SECONDS)).isEqualTo("SHP003")
        assertState(orderId, OrderStatus.CANCELLED, ShippingStatus.CANCELLED)
    }

    enum class StartableShape(val sql: String?) {
        NO_ROW(null),
        CONFIRMED_BY_COLUMN("UPDATE saga_event_logs SET remote_completed = true"),
        CONFIRMED_BY_STEP_BEFORE_THE_COLUMN(
            "INSERT INTO saga_event_log_steps (saga_event_log_id, step) SELECT id, 'REMOTE_COMPLETED' FROM saga_event_logs"
        ),
        TIMED_OUT("UPDATE saga_event_logs SET timed_out = true"),
        OTHER_EVENT_TYPE("UPDATE saga_event_logs SET event_type = 'PAYMENT_COMPENSATION'")
    }

    @ParameterizedTest
    @EnumSource(StartableShape::class)
    fun 기다리는_결제_완료_행이_없으면_시작하고_판매자에게도_기다린다고_하지_않는다(shape: StartableShape) {
        val orderId = savePreparingOrder()
        shape.sql?.let {
            saveSaga(orderId)
            jdbcTemplate.update(it)
        }

        assertThat(stockConfirmationWindow.orderIdsAwaitingConfirmation(orderItemRepository.findByOrderId(orderId))).isEmpty()
        assertThat(codeOf { start(Entry.BY_SHIPPING, orderId) }).isNull()
        assertState(orderId, OrderStatus.SHIPPED, ShippingStatus.IN_TRANSIT)
    }

    @Test
    fun 예약한_상품이_없는_주문은_행이_열려_있어도_시작한다() {
        val orderId = savePreparingOrder(reservationId = null)
        saveSaga(orderId)

        assertThat(codeOf { start(Entry.BY_SHIPPING, orderId) }).isNull()
    }

    @Test
    fun 판매자에게_기다린다고_알려_주는_주문은_시작이_거절되는_주문과_같다() {
        val open = savePreparingOrder("rsv-open")
        saveSaga(open, "first") { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
        saveSaga(open, "second")
        saveSaga(open, "third")
        val claimed = savePreparingOrder("rsv-claimed")
        saveSaga(claimed) { it.claimTimeout() }
        val confirmed = savePreparingOrder("rsv-confirmed")
        saveSaga(confirmed) { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
        val orderIds = listOf(open, claimed, confirmed)

        val awaiting = stockConfirmationWindow.orderIdsAwaitingConfirmation(orderItemRepository.findByOrderIdIn(orderIds))

        assertThat(awaiting).containsExactlyInAnyOrder(open, claimed)
        assertThat(orderIds.filter { codeOf { start(Entry.BY_ORDER, it) } == "SHP010" }).containsExactlyInAnyOrder(open, claimed)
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
