package com.hoppingmall.order.order.service

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.RefundItem
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.order.refund.dto.request.RefundApprovalRequest
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundPaymentProcessingException
import com.hoppingmall.order.refund.service.RefundCommandServiceImpl
import com.hoppingmall.order.refund.service.RefundEventPublisher
import com.hoppingmall.order.support.ProductStockServer.Answer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("재고 확정이 끝나지 않은 주문의 환불과 자동 취소 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(RefundCommandServiceImpl::class, StockConfirmationWindow::class)
class RefundBeforeStockConfirmedMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    enum class SagaCancel { TIMEOUT, CONFIRM_REFUSED }

    enum class RefundableSaga {
        NO_ROW, REMOTE_COMPLETED, STEP_WITHOUT_COLUMN, COLUMN_WITHOUT_STEP, TIMED_OUT, OTHER_ORDER_OPEN, OTHER_EVENT_OPEN
    }

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var refundItemRepository: RefundItemRepository

    @MockitoBean
    private lateinit var refundEventPublisher: RefundEventPublisher

    private val publishedRefunds = CopyOnWriteArrayList<RefundCompletedEvent>()

    @BeforeEach
    fun capturePublishedRefunds() {
        whenever(refundEventPublisher.publishRefundCompletedEvent(any())).thenAnswer {
            publishedRefunds.add(it.getArgument(0))
            Unit
        }
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 재고_확정_전에_부분_환불을_요청한_주문이_자동으로_취소돼도_재고는_한_번만_돌아온다(cancel: SagaCancel) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)

        runCatching { requestRefund(orderId) }
        finishPublishedRefundsAsPaymentService()
        cancelBySaga(orderId, cancel)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 신청만_된_환불이_있는_주문이_자동으로_취소된_뒤_판매자가_승인해도_재고는_한_번만_돌아온다(cancel: SagaCancel) {
        val orderId = savePaidOrder(OrderedItem(PRODUCT_B, 2))
        saveOpenSaga(orderId)
        val refundId = saveRequestedRefund(orderId)

        cancelBySaga(orderId, cancel)
        runCatching { refundCommandService.approveRefund(refundId, SELLER_ID) }
        finishPublishedRefundsAsPaymentService()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 결제_완료_주문이_재고_확정을_기다리면_RFD019로_거절하고_아무것도_남기지_않는다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId, openedAt = LocalDateTime.now().minusSeconds(90))

        val refusal = refusalOf { requestRefund(orderId) }

        assertThat(refusal.errorCode.code).isEqualTo("RFD019")
        assertThat(refusal.retryAfterSeconds).isBetween(90L, 120L)
        assertThat(refundStatuses(orderId)).isEmpty()
        assertThat(publishedRefunds).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun RFD019를_받은_주문은_시간_초과가_맡은_뒤에도_전체_취소할_수_있고_재고는_한_번_돌아온다(claimed: Boolean) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId) { if (claimed) it.claimTimeout() }

        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD019")
        orderCommandService.cancelOrder(BUYER_ID, orderId)
        cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-completed-1"))

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @ParameterizedTest
    @ValueSource(strings = ["SHIPPED", "DELIVERED"])
    fun 재고_확정_전에_배송이_시작된_주문은_전체_취소를_말하지_않는_RFD020으로_거절한다(status: String) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        putOrderStatus(orderId, status)

        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD020")
        assertThat(errorCodeOf { orderCommandService.cancelOrder(BUYER_ID, orderId) }).isEqualTo("ORD003")
    }

    @Test
    fun 기다리는_환불만_있는_주문은_전체_취소할_수_있어_RFD019로_거절한다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        saveRequestedRefund(orderId)

        assertThat(errorCodeOf { requestRefund(orderId, productId = PRODUCT_B, quantity = 2) }).isEqualTo("RFD019")
        orderCommandService.cancelOrder(BUYER_ID, orderId)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_REQUESTED.name)
    }

    @Test
    fun 거절된_환불만_있는_주문은_전체_취소할_수_있어_RFD019로_거절한다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        refundCommandService.rejectRefund(saveRequestedRefund(orderId), SELLER_ID, RefundApprovalRequest("사유 확인 안 됨"))

        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD019")
        orderCommandService.cancelOrder(BUYER_ID, orderId)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_REQUESTED.name)
    }

    @Test
    fun 삭제된_환불만_있는_주문은_전체_취소할_수_있어_RFD019로_거절한다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        saveRequestedRefund(orderId)
        jdbcTemplate.update("UPDATE refund_items SET deleted_at = NOW(6)")
        jdbcTemplate.update("UPDATE refunds SET deleted_at = NOW(6)")

        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD019")
        orderCommandService.cancelOrder(BUYER_ID, orderId)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_REQUESTED.name)
    }

    @Test
    fun 재고_확정이_끝나면_거절됐던_환불을_받는다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD019")

        completePayment(orderId)

        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @ParameterizedTest
    @EnumSource(RefundableSaga::class)
    fun 재고_확정을_더_기다리지_않는_주문의_환불은_막지_않는다(saga: RefundableSaga) {
        val orderId = savePaidOrder()
        when (saga) {
            RefundableSaga.NO_ROW -> Unit
            RefundableSaga.REMOTE_COMPLETED -> saveOpenSaga(orderId) { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
            RefundableSaga.STEP_WITHOUT_COLUMN -> {
                saveOpenSaga(orderId) { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
                jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = false")
            }
            RefundableSaga.COLUMN_WITHOUT_STEP -> {
                saveOpenSaga(orderId)
                jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = true")
            }
            RefundableSaga.TIMED_OUT -> saveOpenSaga(orderId) { it.markAsTimedOut() }
            RefundableSaga.OTHER_ORDER_OPEN -> saveOpenSaga(orderId + 1_000)
            RefundableSaga.OTHER_EVENT_OPEN -> saveOpenSaga(orderId, eventType = "PAYMENT_CANCELLATION_FAILED")
        }

        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 예약_id가_없는_주문은_결제_완료_처리가_끝나면_환불을_받는다() {
        val orderId = savePayingOrder(OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2))

        completePayment(orderId)

        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 결제_완료가_다시_오거나_다른_거래로_또_와도_환불을_막지_않는다() {
        val orderId = savePayingOrder(OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), OrderedItem(PRODUCT_B, 2, "rsv-b", "CLAIMED"))
        completePayment(orderId)

        completePayment(orderId)
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, "txn-second"))

        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 확정_전에_배송된_주문의_확정이_거절되면_자동으로_취소되지_않고_환불을_받는다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        putOrderStatus(orderId, "SHIPPED")
        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD020")

        refuseConfirmation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.SHIPPED.name)
        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 확정_전에_배송된_주문은_시간이_지나도_확정하기_전에는_환불을_받지_않고_확정한_뒤에_받는다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        putOrderStatus(orderId, "SHIPPED")
        sagaTimeoutScheduler().checkTimedOutSagas()
        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD020")

        liveOrderStockConfirmation().confirmOverdue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.SHIPPED.name)
        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 시간_초과로_닫힌_주문이_환불된_뒤_다시_온_결제_완료의_확정이_거절돼도_주문을_취소하지_않는다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId) { it.markAsTimedOut() }
        requestRefund(orderId)
        finishPublishedRefundsAsPaymentService()

        refuseConfirmation(orderId)
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertThat(sagaSteps(EVENT_ID)).contains(SagaEventLog.REMOTE_COMPLETED)
        verify(sagaCompensationMetrics).recordSkippedForRefund()
        assertStocks(stockOfA = 10, stockOfB = 8)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun 시간_초과로_닫힌_주문에_남은_환불이_없으면_다시_온_결제_완료의_확정_거절은_전처럼_주문을_취소한다(rejectedRefund: Boolean) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId) { it.markAsTimedOut() }
        if (rejectedRefund) {
            refundCommandService.rejectRefund(saveRequestedRefund(orderId), SELLER_ID, RefundApprovalRequest("사유 확인 안 됨"))
        }

        refuseConfirmation(orderId)
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        verify(sagaCompensationMetrics, never()).recordSkippedForRefund()
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun 신청만_된_환불이_있으면_행이_열려_있든_닫혀_있든_확정_거절이_주문을_취소하고_뒤의_승인은_거절한다(closed: Boolean) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId) { if (closed) it.markAsTimedOut() }
        val refundId = saveRequestedRefund(orderId)

        refuseConfirmation(orderId)
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(errorCodeOf { approve(refundId) }).isEqualTo("RFD022")
        assertThat(publishedRefunds).isEmpty()
        verify(sagaCompensationMetrics, never()).recordSkippedForRefund()
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 삭제된_끝난_환불만_있으면_닫힌_행의_확정_거절도_주문을_취소한다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId) { it.markAsTimedOut() }
        requestRefund(orderId)
        jdbcTemplate.update("UPDATE refunds SET deleted_at = NOW(6)")

        refuseConfirmation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
    }

    @Test
    fun 다른_주문의_끝난_환불은_닫힌_행의_확정_거절이_주문을_취소하는_것을_막지_않는다() {
        val otherOrderId = saveOtherPaidOrder()
        assertThat(requestRefund(otherOrderId).status).isEqualTo(RefundStatus.COMPLETED)
        val orderId = savePaidOrder()
        saveOpenSaga(orderId) { it.markAsTimedOut() }

        refuseConfirmation(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(orderStatus(otherOrderId)).isEqualTo(OrderStatus.PAID.name)
        verify(sagaCompensationMetrics, never()).recordSkippedForRefund()
    }

    @Test
    fun 다른_주문의_환불이_있어도_전체_취소할_수_있는_주문은_RFD019로_거절한다() {
        saveRequestedRefund(saveOtherPaidOrder())
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)

        assertThat(errorCodeOf { requestRefund(orderId) }).isEqualTo("RFD019")
        orderCommandService.cancelOrder(BUYER_ID, orderId)
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCEL_REQUESTED.name)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun 확정_완료가_칼럼이나_단계_한쪽에만_남은_주문이_환불된_뒤_확정이_거절돼도_주문을_취소하지_않는다(columnOnly: Boolean) {
        val orderId = savePaidOrder()
        if (columnOnly) {
            saveOpenSaga(orderId)
            jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = true")
        } else {
            saveOpenSaga(orderId) { it.markStepCompleted(SagaEventLog.REMOTE_COMPLETED) }
            jdbcTemplate.update("UPDATE saga_event_logs SET remote_completed = false")
        }
        requestRefund(orderId)
        finishPublishedRefundsAsPaymentService()

        orderSagaConsumer.compensateFailedConfirmation(EVENT_ID, PaymentCompletedEvent(orderId = orderId, transactionId = EVENT_ID))
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertStocks(stockOfA = 10, stockOfB = 8)
    }

    @Test
    fun 확정을_묻는_사이_다른_처리가_단계를_닫고_환불까지_끝나면_늦은_확정_거절이_주문을_취소하지_않는다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        productServer.answerNext(Answer.NOT_CONFIRMED)
        val confirm = productServer.holdNextAnswer()
        val late = executor.submit { completePayment(orderId) }
        confirm.awaitArrival()
        TransactionTemplate(transactionManager).execute {
            orderRepository.lockById(orderId)
            val log = sagaEventLogRepository.findByEventId(EVENT_ID)!!
            log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
            sagaEventLogRepository.save(log)
        }
        requestRefund(orderId)
        finishPublishedRefundsAsPaymentService()

        confirm.release()
        late.get(20, TimeUnit.SECONDS)
        runStockRestorationWhenDue()

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID.name)
        assertStocks(stockOfA = 10, stockOfB = 8)
    }

    @Test
    fun 확정을_묻는_사이에_온_환불은_거절하고_주문은_그대로_확정된다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        val confirm = productServer.holdNextAnswer()
        val completion = executor.submit { completePayment(orderId) }
        confirm.awaitArrival()

        val refused = errorCodeOf { requestRefund(orderId) }
        confirm.release()
        completion.get(20, TimeUnit.SECONDS)

        assertThat(refused).isEqualTo("RFD019")
        assertThat(requestRefund(orderId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 주문_잠금을_기다린_환불_요청은_먼저_끝난_재고_확정을_본다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)

        val requested = waitForOrderLockWhile(orderId, { requestRefund(orderId) }) { completePayment(orderId) }

        assertThat(requested.getOrThrow().status).isEqualTo(RefundStatus.COMPLETED)
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 주문_잠금을_기다린_환불_요청은_먼저_끝난_자동_취소를_본다(cancel: SagaCancel) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)

        val requested = waitForOrderLockWhile(orderId, { requestRefund(orderId) }) { startSagaCancel(orderId, cancel) }
        finishPublishedRefundsAsPaymentService()
        runStockRestorationWhenDue()

        assertThat(codeOf(requested)).isEqualTo("RFD005")
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 주문_잠금을_기다린_환불_요청은_먼저_끝난_사용자_취소를_본다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)

        val requested = waitForOrderLockWhile(orderId, { requestRefund(orderId) }) { orderCommandService.cancelOrder(BUYER_ID, orderId) }

        assertThat(codeOf(requested)).isEqualTo("RFD005")
        assertThat(refundStatuses(orderId)).isEmpty()
    }

    @Test
    fun 재고_확정_전에_판매자가_승인하면_RFD021로_거절하고_확정된_뒤에는_승인된다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId, openedAt = LocalDateTime.now().minusSeconds(90))
        val refundId = saveRequestedRefund(orderId)

        val refusal = refusalOf { approve(refundId) }
        assertThat(refusal.errorCode.code).isEqualTo("RFD021")
        assertThat(refusal.retryAfterSeconds).isBetween(90L, 120L)
        assertThat(refundStatuses(orderId)).containsExactly("REQUESTED")
        assertThat(publishedRefunds).isEmpty()

        completePayment(orderId)

        assertThat(approve(refundId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @Test
    fun 재고_확정_전에도_판매자는_환불을_거절할_수_있다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        val refundId = saveRequestedRefund(orderId)

        val rejected = refundCommandService.rejectRefund(refundId, SELLER_ID, RefundApprovalRequest("사유 확인 안 됨"))

        assertThat(rejected.status).isEqualTo(RefundStatus.REJECTED)
    }

    @Test
    fun 취소된_주문의_환불_승인은_RFD022로_거절하고_거절로_마무리할_수_있다() {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        val refundId = saveRequestedRefund(orderId)
        cancelBySaga(orderId, SagaCancel.TIMEOUT)

        assertThat(errorCodeOf { approve(refundId) }).isEqualTo("RFD022")
        assertThat(refundStatuses(orderId)).containsExactly("REQUESTED")
        refundCommandService.rejectRefund(refundId, SELLER_ID, RefundApprovalRequest("취소된 주문"))

        assertThat(refundStatuses(orderId)).containsExactly("REJECTED")
        assertThat(errorCodeOf { approve(refundId) }).isEqualTo("RFD003")
        assertThat(publishedRefunds).isEmpty()
    }

    @Test
    fun 전체_환불로_끝난_주문에_남은_환불은_전처럼_승인할_수_있다() {
        val orderId = savePaidOrder()
        val refundId = saveRequestedRefund(orderId)
        putOrderStatus(orderId, "REFUNDED")

        assertThat(approve(refundId).status).isEqualTo(RefundStatus.COMPLETED)
    }

    @ParameterizedTest
    @EnumSource(SagaCancel::class)
    fun 주문_잠금을_기다린_승인은_먼저_끝난_자동_취소를_보고_거절된다(cancel: SagaCancel) {
        val orderId = savePaidOrder()
        saveOpenSaga(orderId)
        val refundId = saveRequestedRefund(orderId)

        val approved = waitForOrderLockWhile(orderId, { approve(refundId) }) { startSagaCancel(orderId, cancel) }
        finishPublishedRefundsAsPaymentService()
        runStockRestorationWhenDue()

        assertThat(codeOf(approved)).isEqualTo("RFD022")
        assertStockRestoredOnce(PRODUCT_A, PRODUCT_B)
    }

    @Test
    fun 같은_환불의_승인_둘이_겹치면_하나만_끝난다() {
        val orderId = savePaidOrder()
        val refundId = saveRequestedRefund(orderId)

        val second = waitForOrderLockWhile(orderId, { approve(refundId) }) { approve(refundId) }

        assertThat(codeOf(second)).isEqualTo("RFD003")
        assertThat(publishedRefunds).hasSize(1)
    }

    private fun <T> waitForOrderLockWhile(orderId: Long, waiting: () -> T, action: () -> Unit): Result<T> {
        val enteredAt = AtomicLong()
        val pending = TransactionTemplate(transactionManager).execute {
            orderRepository.lockById(orderId)
            val submitted = executor.submit(Callable {
                enteredAt.set(System.currentTimeMillis())
                runCatching(waiting)
            })
            awaitLockWait(submitted, enteredAt, "환불 요청·승인", "orders")
            action()
            submitted
        }!!
        return pending.get(20, TimeUnit.SECONDS)
    }

    private fun approve(refundId: Long): RefundResponse = refundCommandService.approveRefund(refundId, SELLER_ID)

    private fun refusalOf(action: () -> Any?): RefundPaymentProcessingException =
        runCatching(action).exceptionOrNull() as RefundPaymentProcessingException

    private fun refundStatuses(orderId: Long): List<String> =
        jdbcTemplate.queryForList("SELECT status FROM refunds WHERE order_id = ? ORDER BY id", String::class.java, orderId)

    private fun putOrderStatus(orderId: Long, status: String) {
        jdbcTemplate.update("UPDATE orders SET status = ? WHERE id = ?", status, orderId)
    }

    private fun assertStocks(stockOfA: Int, stockOfB: Int) {
        assertThat(listOf(productServer.stock(PRODUCT_A), productServer.stock(PRODUCT_B)))
            .`as`("product가 받은 요청 %s", productServer.received)
            .containsExactly(stockOfA, stockOfB)
    }

    private fun savePayingOrder(vararg items: OrderedItem): Long =
        saveOrder(OrderStatus.PAYING, *items).also { givenSuccessfulPayment(it) }

    private fun savePaidOrder(itemOfB: OrderedItem = OrderedItem(PRODUCT_B, 2, "rsv-b", "CLAIMED")): Long {
        val orderId = saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3, "rsv-a", "CLAIMED"), itemOfB)
        givenSuccessfulPayment(orderId)
        return orderId
    }

    private fun saveOtherPaidOrder(): Long =
        saveOrder(OrderStatus.PAID, OrderedItem(PRODUCT_A, 3), OrderedItem(PRODUCT_B, 2)).also { givenSuccessfulPayment(it) }

    private fun givenSuccessfulPayment(orderId: Long) {
        val payment = PaymentInfo(
            id = PAYMENT_ID, orderId = orderId, amount = BigDecimal("50000"),
            pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
        )
        whenever(paymentQueryPort.findByOrderId(orderId)).thenReturn(payment)
        whenever(paymentQueryPort.findById(PAYMENT_ID)).thenReturn(payment)
    }

    private fun itemIdOf(orderId: Long, productId: Long): Long =
        orderItemRepository.findByOrderId(orderId).single { it.productId == productId }.id!!

    private fun requestRefund(orderId: Long, productId: Long = PRODUCT_A, quantity: Int = 3): RefundResponse =
        refundCommandService.requestRefund(
            BUYER_ID,
            RefundCreateRequest(
                orderId = orderId, reason = RefundReason.CHANGE_OF_MIND,
                items = listOf(RefundItemRequest(itemIdOf(orderId, productId), quantity))
            )
        )

    private fun saveRequestedRefund(orderId: Long): Long {
        val refundId = refundRepository.save(
            Refund.create(
                orderId = orderId, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = SELLER_ID,
                reason = RefundReason.DEFECTIVE, reasonDetail = null,
                refundAmount = BigDecimal("30000"), isFullRefund = false
            )
        ).id!!
        refundItemRepository.save(
            RefundItem.create(
                refundId = refundId, orderItemId = itemIdOf(orderId, PRODUCT_A), productId = PRODUCT_A,
                productName = "상품-$PRODUCT_A", productPrice = BigDecimal("10000"), quantity = 3, refundPrice = BigDecimal("30000")
            )
        )
        return refundId
    }

    private fun finishPublishedRefundsAsPaymentService() {
        publishedRefunds.forEach { event ->
            event.items.forEach {
                productServer.increaseAsPaymentService(it.productId, it.quantity, "refund-${event.refundId}-item-${it.orderItemId}")
            }
        }
    }

    private fun cancelBySaga(orderId: Long, cancel: SagaCancel) {
        startSagaCancel(orderId, cancel)
        runStockRestorationWhenDue()
    }

    private fun startSagaCancel(orderId: Long, cancel: SagaCancel) {
        when (cancel) {
            SagaCancel.TIMEOUT -> sagaTimeoutScheduler().checkTimedOutSagas()
            SagaCancel.CONFIRM_REFUSED -> refuseConfirmation(orderId)
        }
    }

    private fun refuseConfirmation(orderId: Long) {
        productServer.answerNext(Answer.NOT_CONFIRMED)
        completePayment(orderId)
    }

    private fun completePayment(orderId: Long) {
        orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
    }

    private fun liveOrderStockConfirmation() = LiveOrderStockConfirmation(
        sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
        TransactionTemplate(transactionManager), mock(), 300_000
    )

    private fun sagaTimeoutScheduler() = SagaTimeoutScheduler(
        sagaEventLogRepository, orderRepository,
        paymentQueryPort, transactionalEventPublisher, TransactionTemplate(transactionManager), sagaCompensationMetrics,
        stockRestorationRecorder, stockRestorationDelivery, paymentReturnRecorder = paymentReturnRecorder
    )

    private fun saveOpenSaga(
        orderId: Long,
        openedAt: LocalDateTime = LocalDateTime.now().minusMinutes(10),
        eventType: String = "PAYMENT_COMPLETED",
        change: (SagaEventLog) -> Unit = {}
    ) {
        val log = SagaEventLog(
            eventId = EVENT_ID,
            eventType = eventType,
            orderId = orderId,
            paymentId = PAYMENT_ID,
            paymentAmount = BigDecimal("50000"),
            createdAt = openedAt
        )
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        change(log)
        sagaEventLogRepository.save(log)
    }

    private fun errorCodeOf(action: () -> Any?): String? = codeOf(runCatching(action))

    private fun codeOf(result: Result<*>): String? = (result.exceptionOrNull() as? BusinessException)?.errorCode?.code

    companion object {
        private const val TRANSACTION_ID = "txn-refund-before-confirm-1"
        private const val EVENT_ID = "payment-completed-$TRANSACTION_ID"
        private const val SELLER_ID = 5L
    }
}
