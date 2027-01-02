package com.hoppingmall.order.order.service

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.metrics.StockConfirmationMetrics
import com.hoppingmall.order.order.domain.SagaEventLog
import com.hoppingmall.order.order.dto.event.PaymentCompletedEvent
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentCancelAnswerServer
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.RefundItem
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.dto.request.RefundApprovalRequest
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.service.RefundCommandServiceImpl
import com.hoppingmall.order.refund.service.RefundEventPublisher
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingCreateRequest
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.ProductStockServer
import com.hoppingmall.order.support.SeveralShippingsPerOrder
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("주문 하나의 결제·취소·환불·배송을 상황마다 정한 표 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(RefundCommandServiceImpl::class, StockConfirmationWindow::class)
class OrderRefundShippingTableMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var refundItemRepository: RefundItemRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @MockitoBean
    private lateinit var refundEventPublisher: RefundEventPublisher

    private val sent = CopyOnWriteArrayList<String>()

    private val moneyReturned = AtomicInteger()

    @Volatile
    private var paymentStatus: String? = null

    private val sagaTimeoutScheduler by lazy {
        SagaTimeoutScheduler(
            sagaEventLogRepository, orderRepository, paymentQueryPort, transactionalEventPublisher,
            TransactionTemplate(transactionManager), sagaCompensationMetrics, stockRestorationRecorder, stockRestorationDelivery, paymentReturnRecorder = paymentReturnRecorder
        )
    }

    private val stockConfirmation by lazy {
        LiveOrderStockConfirmation(
            sagaEventLogRepository, orderRepository, orderItemRepository, inventoryCommandPort,
            TransactionTemplate(transactionManager), StockConfirmationMetrics(meterRegistry), orderSagaConsumer
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cells")
    fun 표의_칸마다_정한_상태와_거절_코드로_끝난다(cell: String) {
        val differences = ROWS.filter { it.cell == cell }.flatMap { row ->
            row.situations.mapNotNull { situation ->
                val expected = row.expected(situation)
                val actual = play(situation, row)
                if (actual == expected) null else "$situation ${row.steps.map { it.event }}\n  표: $expected\n  실제: $actual"
            }
        }

        assertThat(differences).`as`(cell).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(TwoSellers::class)
    fun 판매자가_둘인_주문도_상황과_들어온_일마다_정한_상태와_거절_코드로_끝난다(situation: TwoSellers) {
        SeveralShippingsPerOrder.allow(jdbcTemplate) {
            val differences = SellerEvent.entries.mapNotNull { event ->
                val orderId = prepare(situation)
                val code = codeOf { fire(event, orderId) }
                val actual = code ?: stateOfTwoSellers(orderId)
                val expected = situation.changes[event] ?: situation.refusals[event]
                if (actual == expected && (code == null || stateOfTwoSellers(orderId) == situation.state)) null
                else "$event\n  표: $expected\n  실제: $actual, ${stateOfTwoSellers(orderId)}"
            }

            assertThat(differences).`as`("$situation ${situation.state}").isEmpty()
        }
    }

    @ParameterizedTest
    @EnumSource(Request::class)
    fun 사람이_부르는_일과_취소_결과와_주문_닫기는_모든_상황에서_답이_정해져_있다(request: Request) {
        val covered = ROWS.filter { it.cell.startsWith("R-") && it.steps.first().event in request.events }.flatMap { it.situations }

        assertThat(covered).containsAll(SITUATIONS)
    }

    @Test
    fun 표의_모든_칸은_행이_있거나_확인하는_다른_테스트가_적혀_있다() {
        val withRow = cells().mapNotNull { CELL_NUMBER.find(it)?.value }.toSet()

        assertThat(CELLS_OF_TABLE - withRow - CELLS_TESTED_ELSEWHERE.keys).`as`("행도 없고 확인하는 테스트도 적지 않은 칸").isEmpty()
        assertThat(CELLS_TESTED_ELSEWHERE.keys.filter { it in withRow || it !in CELLS_OF_TABLE }).`as`("행이 있거나 표에 없는데 다른 테스트를 적은 칸").isEmpty()
        assertThat(withRow - CELLS_OF_TABLE).`as`("표에 없는 칸의 행").isEmpty()
    }

    @Test
    fun 행이_여러_개인_칸은_적어_둔_행_수와_같아_한_행만_사라져도_알_수_있다() {
        val counts = ROWS.groupingBy { CELL_NUMBER.find(it.cell)!!.value }.eachCount().filterValues { it > 1 }

        assertThat(counts).isEqualTo(CELLS_WITH_SEVERAL_ROWS)
    }

    private fun play(situation: Situation, row: Row): Outcome {
        val orderId = prepare(situation)
        val codes = if (row.overlapped) {
            playOverlapped(orderId, row.steps[0].event, row.steps[1].event)
        } else {
            row.steps.map { codeOf { fire(it.event, orderId) } }
        }
        return Outcome(codes, stateOf(orderId), restoration(orderId) != null, sent.toList(), moneyReturned.get())
    }

    private fun playOverlapped(orderId: Long, first: Event, second: Event): List<String?> {
        var firstCode: String? = null
        val pending = TransactionTemplate(transactionManager).execute { transaction ->
            firstCode = codeOf { fire(first, orderId) }
            if (firstCode != null) transaction.setRollbackOnly()
            executor.submit(Callable { codeOf { fire(second, orderId) } }).also(::awaitDoneOrWaiting)
        }!!
        return listOf(firstCode, pending.get(20, TimeUnit.SECONDS))
    }

    private fun awaitDoneOrWaiting(pending: Future<*>) {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            if (pending.isDone || lockWaitCount("orders") + lockWaitCount("refunds") > 0) return
            Thread.sleep(5)
        }
        throw AssertionError("뒤에 온 일이 15초 안에 끝나지도 잠금을 기다리지도 않았다")
    }

    private fun prepare(situation: TwoSellers): Long {
        val orderId = prepare(at(6).shipping(null).first())
        jdbcTemplate.update("UPDATE order_items SET seller_id = ? WHERE order_id = ? AND product_id = ?", OTHER_SELLER_ID, orderId, PRODUCT_B)
        listOf(SELLER_ID to situation.shippingOfA, OTHER_SELLER_ID to situation.shippingOfB).forEach { (sellerId, status) ->
            if (status != null) saveShipping(orderId, status, sellerId)
        }
        if (situation.isBRefunded) {
            saveRefund(orderId, RecordedRefund.ALL_OF_B_DONE)
            jdbcTemplate.update("UPDATE refunds SET seller_id = ? WHERE order_id = ?", OTHER_SELLER_ID, orderId)
        }
        jdbcTemplate.update(
            "UPDATE orders SET status = ?, delivered_at = ? WHERE id = ?",
            situation.order, LocalDateTime.now().takeIf { situation.order == "DELIVERED" }, orderId
        )
        return orderId
    }

    private fun fire(event: SellerEvent, orderId: Long) {
        when (event) {
            SellerEvent.CANCEL -> fire(Event.CANCEL, orderId)
            SellerEvent.CLOSE -> fire(Event.CLOSE, orderId)
            SellerEvent.REFUND_A -> fire(Event.REQUEST_ALL_OF_A, orderId)
            SellerEvent.REFUND_B -> request(orderId, RefundReason.CHANGE_OF_MIND, PRODUCT_B to QUANTITY_B)
            SellerEvent.REGISTER_A -> register(orderId, SELLER_ID)
            SellerEvent.REGISTER_B -> register(orderId, OTHER_SELLER_ID)
            SellerEvent.START_A -> moveShippingOf(SELLER_ID, orderId, ShippingStatus.IN_TRANSIT)
            SellerEvent.START_B -> moveShippingOf(OTHER_SELLER_ID, orderId, ShippingStatus.IN_TRANSIT)
            SellerEvent.DELIVER_A -> moveShippingOf(SELLER_ID, orderId, ShippingStatus.DELIVERED)
            SellerEvent.DELIVER_B -> moveShippingOf(OTHER_SELLER_ID, orderId, ShippingStatus.DELIVERED)
            SellerEvent.FAIL_A -> moveShippingOf(SELLER_ID, orderId, ShippingStatus.FAILED)
            SellerEvent.FAIL_B -> moveShippingOf(OTHER_SELLER_ID, orderId, ShippingStatus.FAILED)
            SellerEvent.CANCEL_SHIPPING_A -> moveShippingOf(SELLER_ID, orderId, ShippingStatus.CANCELLED)
            SellerEvent.CANCEL_SHIPPING_B -> moveShippingOf(OTHER_SELLER_ID, orderId, ShippingStatus.CANCELLED)
        }
    }

    private fun register(orderId: Long, sellerId: Long) {
        shippingCommandService.createShipping(
            sellerId, ShippingCreateRequest(orderId, "택배", "T-NEW", "받는 사람", "010-0000-0000", "서울"), false
        )
    }

    private fun moveShippingOf(sellerId: Long, orderId: Long, status: ShippingStatus) {
        val shippingId = jdbcTemplate.queryForList(
            "SELECT id FROM shippings WHERE order_id = ? AND seller_id = ?", Long::class.java, orderId, sellerId
        ).singleOrNull()
        shippingCommandService.updateShippingStatus(sellerId, shippingId ?: 0L, ShippingStatusUpdateRequest(status), false)
    }

    private fun stateOfTwoSellers(orderId: Long): String {
        val shippings = jdbcTemplate.queryForList("SELECT seller_id, status FROM shippings WHERE order_id = ?", orderId)
            .associate { (it["seller_id"] as Number).toLong() to it["status"] }
        return "${orderStatus(orderId)} ${shippings[SELLER_ID]} ${shippings[OTHER_SELLER_ID]}"
    }

    private fun prepare(situation: Situation): Long {
        givenPublishers()
        val orderId = TransactionTemplate(transactionManager).execute {
            cleanTables()
            setUpStockRestore()
            save(situation)
        }!!
        givenPaymentOf(orderId, situation.payment)
        givenPaymentAnswersCancel(situation.payment)
        sent.clear()
        return orderId
    }

    private fun save(situation: Situation): Long {
        val reservation = if (situation.stock == Stock.CONFIRMED) "CONFIRMED" else "CLAIMED"
        val orderId = saveOrder(
            OrderStatus.PAID, OrderedItem(PRODUCT_A, QUANTITY_A, "rsv-a", reservation), OrderedItem(PRODUCT_B, QUANTITY_B, "rsv-b", reservation)
        )
        jdbcTemplate.update(
            "UPDATE orders SET status = ?, delivered_at = ? WHERE id = ?",
            situation.order, LocalDateTime.now().takeIf { situation.order == "DELIVERED" }, orderId
        )
        situation.refunds.forEach { saveRefund(orderId, it) }
        situation.shipping?.let { saveShipping(orderId, it) }
        if (situation.stock != Stock.NO_SAGA) saveSaga(orderId, situation.stock)
        return orderId
    }

    private fun saveRefund(orderId: Long, recorded: RecordedRefund) {
        val refund = refundRepository.saveAndFlush(
            Refund.create(
                orderId = orderId, paymentId = PAYMENT_ID, buyerId = BUYER_ID, sellerId = SELLER_ID,
                reason = RefundReason.DEFECTIVE, reasonDetail = null,
                refundAmount = BigDecimal(10000 * (recorded.quantityOfA + recorded.quantityOfB)), isFullRefund = recorded.full
            )
        )
        jdbcTemplate.update("UPDATE refunds SET status = ? WHERE id = ?", recorded.status, refund.id)
        listOf(PRODUCT_A to recorded.quantityOfA, PRODUCT_B to recorded.quantityOfB).filter { it.second > 0 }.forEach { (product, quantity) ->
            refundItemRepository.save(
                RefundItem.create(
                    refundId = refund.id!!, orderItemId = itemIdOf(orderId, product), productId = product,
                    productName = "상품-$product", productPrice = BigDecimal("10000"), quantity = quantity
                )
            )
        }
    }

    private fun saveShipping(orderId: Long, status: String, sellerId: Long? = null) {
        shippingRepository.saveAndFlush(
            Shipping.create(
                orderId = orderId, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-$orderId",
                recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울", sellerId = sellerId
            )
        )
        jdbcTemplate.update("UPDATE shippings SET status = ? WHERE order_id = ? AND seller_id <=> ?", status, orderId, sellerId)
    }

    private fun saveSaga(orderId: Long, stock: Stock) {
        val log = SagaEventLog(
            eventId = "payment-completed-$TRANSACTION_ID", eventType = "PAYMENT_COMPLETED", orderId = orderId,
            paymentId = PAYMENT_ID, paymentAmount = BigDecimal("50000"), createdAt = LocalDateTime.now().minusMinutes(10)
        )
        log.markStepCompleted(SagaEventLog.LOCAL_COMPLETED)
        if (stock == Stock.CONFIRMED) log.markStepCompleted(SagaEventLog.REMOTE_COMPLETED)
        if (stock == Stock.TIMEOUT_CLAIMED) log.claimTimeout()
        sagaEventLogRepository.save(log)
    }

    private fun givenPublishers() {
        doAnswer { call ->
            call.getArgument<String>(2).takeIf { "Notification" !in it }?.let { sent.add(it) }
            Unit
        }.whenever(transactionalEventPublisher).publishEvent(any(), any(), any(), any(), any(), anyOrNull())
        doAnswer {
            sent.add("RefundCompleted")
            Unit
        }.whenever(refundEventPublisher).publishRefundCompletedEvent(any())
    }

    private fun givenPaymentOf(orderId: Long, status: String?) {
        val payment = status?.let {
            PaymentInfo(
                id = PAYMENT_ID, orderId = orderId, amount = BigDecimal("50000"),
                pointAmount = BigDecimal.ZERO, couponId = null, status = it
            )
        }
        doAnswer { payment }.whenever(paymentQueryPort).findByOrderId(orderId)
        doAnswer { payment }.whenever(paymentQueryPort).findByOrderIdOrThrowIfUnavailable(orderId)
        doAnswer { payment }.whenever(paymentQueryPort).findById(PAYMENT_ID)
        doAnswer { status }.whenever(paymentQueryPort).findStatusAfterRunningChange(orderId)
    }

    private fun givenPaymentAnswersCancel(status: String?) {
        paymentStatus = status
        moneyReturned.set(0)
        paymentServer.answers { observer ->
            val answer = when (paymentStatus) {
                "SUCCESS" -> PaymentCancelAnswerServer.cancelled()
                "CANCELLED" -> PaymentCancelAnswerServer.cancelled(already = true)
                "PENDING" -> PaymentCancelAnswerServer.pending()
                "REFUNDED" -> PaymentCancelAnswerServer.notCancellable("REFUNDED")
                else -> PaymentCancelAnswerServer.noPayment()
            }
            if (paymentStatus == "SUCCESS") {
                paymentStatus = "CANCELLED"
                moneyReturned.incrementAndGet()
            }
            answer(observer)
        }
    }

    private fun givenPaymentUnavailable(orderId: Long) {
        val unavailable = PaymentQueryUnavailableException("결제 응답 없음", RuntimeException())
        doAnswer { throw unavailable }.whenever(paymentQueryPort).findByOrderId(orderId)
        doAnswer { throw unavailable }.whenever(paymentQueryPort).findByOrderIdOrThrowIfUnavailable(orderId)
        doAnswer { throw unavailable }.whenever(paymentQueryPort).findById(PAYMENT_ID)
        doAnswer { throw unavailable }.whenever(paymentQueryPort).findStatusAfterRunningChange(orderId)
    }

    private fun fire(event: Event, orderId: Long) {
        when (event) {
            Event.PAYMENT_COMPLETED -> orderSagaConsumer.handlePaymentCompleted(paymentCompletedMessage(orderId, TRANSACTION_ID))
            Event.PAYMENT_CANCELLED -> orderSagaConsumer.handlePaymentCompensation(paymentCancelledMessage(orderId, "payment-cancelled-1"))
            Event.STOCK_REFUSED -> orderSagaConsumer.compensateFailedConfirmation(
                "payment-completed-$TRANSACTION_ID",
                PaymentCompletedEvent(
                    paymentId = PAYMENT_ID, orderId = orderId, userId = BUYER_ID, amount = BigDecimal("50000"), transactionId = TRANSACTION_ID
                )
            )
            Event.CANCEL_DONE -> cancellationResultConsumer.handleCancellationResult(cancellationCompletedMessage(orderId, "cancel-done-1"))
            Event.CANCEL_FAILED -> cancellationResultConsumer.handleCancellationResult(cancellationFailedMessage(orderId, "cancel-failed-1"))
            Event.ORDER_TIMEOUT -> expireOrder(orderId)
            Event.ORDER_TIMEOUT_AFTER_RETRIES -> {
                jdbcTemplate.update("UPDATE orders SET cancel_retry_count = 3 WHERE id = ?", orderId)
                expireOrder(orderId)
            }
            Event.STOCK_RESENT -> stockConfirmation.confirmDue()
            Event.STOCK_RESENT_AND_REFUSED -> {
                productServer.answerNext(ProductStockServer.Answer.NOT_CONFIRMED)
                stockConfirmation.confirmDue()
            }
            Event.FIVE_MINUTES_PASS -> sagaTimeoutScheduler.checkTimedOutSagas()
            Event.STOCK_LIMIT -> {
                jdbcTemplate.update("UPDATE saga_event_logs SET created_at = created_at - INTERVAL 23 HOUR")
                sagaTimeoutScheduler.checkTimedOutSagas()
            }
            Event.TIME_PASSES -> runPaymentReturnWhenDue()
            Event.CANCEL -> orderCommandService.cancelOrder(BUYER_ID, orderId)
            Event.CLOSE -> internalOrderCloseService.close(orderId)
            Event.REQUEST -> request(orderId, RefundReason.CHANGE_OF_MIND, PRODUCT_A to 1)
            Event.REQUEST_DEFECT -> request(orderId, RefundReason.DEFECTIVE, PRODUCT_A to 1)
            Event.REQUEST_ALL_OF_A -> request(orderId, RefundReason.CHANGE_OF_MIND, PRODUCT_A to QUANTITY_A)
            Event.REQUEST_ALL_OF_B -> request(orderId, RefundReason.DEFECTIVE, PRODUCT_B to QUANTITY_B)
            Event.REQUEST_WHOLE_ORDER -> request(orderId, RefundReason.CHANGE_OF_MIND, PRODUCT_A to QUANTITY_A, PRODUCT_B to QUANTITY_B)
            Event.REQUEST_LATE -> {
                deliveredAt(orderId, LocalDateTime.now().minusDays(9))
                request(orderId, RefundReason.CHANGE_OF_MIND, PRODUCT_A to 1)
            }
            Event.REQUEST_DEFECT_LATE -> {
                deliveredAt(orderId, LocalDateTime.now().minusMonths(4))
                request(orderId, RefundReason.DEFECTIVE, PRODUCT_A to 1)
            }
            Event.APPROVE -> refundCommandService.approveRefund(answeredRefundId(orderId), SELLER_ID)
            Event.APPROVE_AS_ADMIN -> refundCommandService.approveRefund(answeredRefundId(orderId), ADMIN_ID, isAdmin = true)
            Event.REJECT -> reject(orderId, SELLER_ID, "첫 사유")
            Event.REJECT_AGAIN -> reject(orderId, SELLER_ID, "둘째 사유")
            Event.REJECT_AS_ADMIN -> reject(orderId, ADMIN_ID, "첫 사유")
            Event.REGISTER -> register(orderId, SELLER_ID)
            Event.START -> moveShipping(orderId, ShippingStatus.IN_TRANSIT)
            Event.START_WITHOUT_PAYMENT_ANSWER -> {
                givenPaymentUnavailable(orderId)
                moveShipping(orderId, ShippingStatus.IN_TRANSIT)
            }
            Event.DELIVER -> moveShipping(orderId, ShippingStatus.DELIVERED)
            Event.FAIL_SHIPPING -> moveShipping(orderId, ShippingStatus.FAILED)
            Event.CANCEL_SHIPPING -> moveShipping(orderId, ShippingStatus.CANCELLED)
        }
    }

    private fun expireOrder(orderId: Long) {
        ageOrder(orderId)
        orderTimeoutScheduler.checkTimedOutOrders()
    }

    private fun deliveredAt(orderId: Long, at: LocalDateTime) {
        jdbcTemplate.update("UPDATE orders SET delivered_at = ? WHERE id = ?", at, orderId)
    }

    private fun request(orderId: Long, reason: RefundReason, vararg items: Pair<Long, Int>) {
        refundCommandService.requestRefund(
            BUYER_ID,
            RefundCreateRequest(
                orderId = orderId, reason = reason,
                items = items.map { (product, quantity) -> RefundItemRequest(itemIdOf(orderId, product), quantity) }
            )
        )
    }

    private fun reject(orderId: Long, userId: Long, reason: String) {
        refundCommandService.rejectRefund(answeredRefundId(orderId), userId, RefundApprovalRequest(rejectionReason = reason), userId == ADMIN_ID)
    }

    private fun moveShipping(orderId: Long, status: ShippingStatus) {
        val shippingId = jdbcTemplate.queryForList("SELECT id FROM shippings WHERE order_id = ?", Long::class.java, orderId).singleOrNull()
        shippingCommandService.updateShippingStatus(SELLER_ID, shippingId ?: 0L, ShippingStatusUpdateRequest(status), false)
    }

    private fun answeredRefundId(orderId: Long): Long = jdbcTemplate.queryForObject(
        "SELECT id FROM refunds WHERE order_id = ? ORDER BY status = 'REQUESTED' DESC, id DESC LIMIT 1", Long::class.java, orderId
    )!!

    private fun itemIdOf(orderId: Long, productId: Long): Long =
        orderItemRepository.findByOrderId(orderId).single { it.productId == productId }.id!!

    private fun codeOf(action: () -> Unit): String? =
        runCatching(action).exceptionOrNull()?.let { (it as? BusinessException)?.errorCode?.code ?: it.toString() }

    private fun stateOf(orderId: Long) = State(
        order = orderStatus(orderId),
        refunds = jdbcTemplate.queryForList(
            "SELECT CONCAT_WS(':', status, rejection_reason) FROM refunds WHERE order_id = ? ORDER BY id", String::class.java, orderId
        ),
        shipping = jdbcTemplate.queryForList("SELECT status FROM shippings WHERE order_id = ?", String::class.java, orderId).singleOrNull()
    )

    enum class Event {
        PAYMENT_COMPLETED, PAYMENT_CANCELLED, STOCK_REFUSED, CANCEL_DONE, CANCEL_FAILED,
        ORDER_TIMEOUT, ORDER_TIMEOUT_AFTER_RETRIES, TIME_PASSES,
        STOCK_RESENT, STOCK_RESENT_AND_REFUSED, FIVE_MINUTES_PASS, STOCK_LIMIT,
        CANCEL, CLOSE,
        REQUEST, REQUEST_DEFECT, REQUEST_ALL_OF_A, REQUEST_ALL_OF_B, REQUEST_WHOLE_ORDER, REQUEST_LATE, REQUEST_DEFECT_LATE,
        APPROVE, APPROVE_AS_ADMIN, REJECT, REJECT_AGAIN, REJECT_AS_ADMIN,
        REGISTER, START, START_WITHOUT_PAYMENT_ANSWER, DELIVER, FAIL_SHIPPING, CANCEL_SHIPPING;

        infix fun refused(code: String) = Step(this, code)
    }

    enum class SellerEvent {
        CANCEL, CLOSE, REFUND_A, REFUND_B, REGISTER_A, REGISTER_B, START_A, START_B,
        DELIVER_A, DELIVER_B, FAIL_A, FAIL_B, CANCEL_SHIPPING_A, CANCEL_SHIPPING_B
    }

    enum class TwoSellers(
        val order: String,
        val shippingOfA: String?,
        val shippingOfB: String?,
        val changes: Map<SellerEvent, String>,
        vararg refused: Pair<String, List<SellerEvent>>,
        val isBRefunded: Boolean = false
    ) {
        A_SENT(
            "SHIPPED", "IN_TRANSIT", null,
            mapOf(
                SellerEvent.REFUND_A to "SHIPPED IN_TRANSIT null",
                SellerEvent.REFUND_B to "SHIPPED IN_TRANSIT null",
                SellerEvent.REGISTER_B to "SHIPPED IN_TRANSIT PREPARING",
                SellerEvent.DELIVER_A to "SHIPPED DELIVERED null",
                SellerEvent.FAIL_A to "PAID FAILED null"
            ),
            "ORD018" to listOf(SellerEvent.CANCEL),
            "ORD003" to listOf(SellerEvent.REGISTER_A),
            "SHP001" to listOf(SellerEvent.START_B, SellerEvent.DELIVER_B, SellerEvent.FAIL_B, SellerEvent.CANCEL_SHIPPING_B),
            "SHP003" to listOf(SellerEvent.START_A, SellerEvent.CANCEL_SHIPPING_A),
            "RFD014" to listOf(SellerEvent.CLOSE)
        ),
        A_ARRIVED(
            "SHIPPED", "DELIVERED", null,
            mapOf(
                SellerEvent.REFUND_A to "SHIPPED DELIVERED null",
                SellerEvent.REFUND_B to "DELIVERED DELIVERED null",
                SellerEvent.REGISTER_B to "SHIPPED DELIVERED PREPARING"
            ),
            "ORD018" to listOf(SellerEvent.CANCEL),
            "ORD003" to listOf(SellerEvent.REGISTER_A),
            "SHP001" to listOf(SellerEvent.START_B, SellerEvent.DELIVER_B, SellerEvent.FAIL_B, SellerEvent.CANCEL_SHIPPING_B),
            "SHP003" to listOf(SellerEvent.START_A, SellerEvent.DELIVER_A, SellerEvent.FAIL_A, SellerEvent.CANCEL_SHIPPING_A),
            "RFD014" to listOf(SellerEvent.CLOSE)
        ),
        A_ARRIVED_AND_B_REFUNDED(
            "DELIVERED", "DELIVERED", null,
            mapOf(SellerEvent.REFUND_A to "DELIVERED DELIVERED null"),
            "ORD003" to listOf(SellerEvent.CANCEL, SellerEvent.REGISTER_A, SellerEvent.REGISTER_B),
            "RFD008" to listOf(SellerEvent.REFUND_B),
            "SHP001" to listOf(SellerEvent.START_B, SellerEvent.DELIVER_B, SellerEvent.FAIL_B, SellerEvent.CANCEL_SHIPPING_B),
            "SHP003" to listOf(SellerEvent.START_A, SellerEvent.DELIVER_A, SellerEvent.FAIL_A, SellerEvent.CANCEL_SHIPPING_A),
            "RFD014" to listOf(SellerEvent.CLOSE),
            isBRefunded = true
        ),
        A_FAILED_AND_B_SENT(
            "SHIPPED", "FAILED", "IN_TRANSIT",
            mapOf(
                SellerEvent.REFUND_A to "SHIPPED FAILED IN_TRANSIT",
                SellerEvent.REFUND_B to "SHIPPED FAILED IN_TRANSIT",
                SellerEvent.REGISTER_A to "SHIPPED PREPARING IN_TRANSIT",
                SellerEvent.DELIVER_B to "SHIPPED FAILED DELIVERED",
                SellerEvent.FAIL_B to "PAID FAILED FAILED"
            ),
            "ORD018" to listOf(SellerEvent.CANCEL),
            "SHP002" to listOf(SellerEvent.REGISTER_B),
            "SHP003" to listOf(
                SellerEvent.START_A, SellerEvent.DELIVER_A, SellerEvent.FAIL_A, SellerEvent.CANCEL_SHIPPING_A,
                SellerEvent.START_B, SellerEvent.CANCEL_SHIPPING_B
            ),
            "RFD014" to listOf(SellerEvent.CLOSE)
        ),
        BOTH_ARRIVED(
            "DELIVERED", "DELIVERED", "DELIVERED",
            mapOf(SellerEvent.REFUND_A to "DELIVERED DELIVERED DELIVERED", SellerEvent.REFUND_B to "DELIVERED DELIVERED DELIVERED"),
            "ORD003" to listOf(SellerEvent.CANCEL, SellerEvent.REGISTER_A, SellerEvent.REGISTER_B),
            "SHP003" to listOf(
                SellerEvent.START_A, SellerEvent.DELIVER_A, SellerEvent.FAIL_A, SellerEvent.CANCEL_SHIPPING_A,
                SellerEvent.START_B, SellerEvent.DELIVER_B, SellerEvent.FAIL_B, SellerEvent.CANCEL_SHIPPING_B
            ),
            "RFD014" to listOf(SellerEvent.CLOSE)
        );

        val state = "$order $shippingOfA $shippingOfB"
        val refusals: Map<SellerEvent, String> = refused.flatMap { (code, events) -> events.map { it to code } }.toMap()
    }

    enum class Request(vararg val events: Event) {
        CANCEL(Event.CANCEL),
        RECEIVE_CANCEL_DONE(Event.CANCEL_DONE),
        RECEIVE_CANCEL_FAILED(Event.CANCEL_FAILED),
        REQUEST_REFUND(Event.REQUEST, Event.REQUEST_DEFECT),
        REGISTER_SHIPPING(Event.REGISTER),
        START_SHIPPING(Event.START),
        COMPLETE_SHIPPING(Event.DELIVER),
        FAIL_SHIPPING(Event.FAIL_SHIPPING),
        CANCEL_SHIPPING(Event.CANCEL_SHIPPING),
        CLOSE(Event.CLOSE)
    }

    enum class Stock { NO_SAGA, WAITING, TIMEOUT_CLAIMED, CONFIRMED }

    enum class RecordedRefund(val status: String, val quantityOfA: Int, val quantityOfB: Int, val full: Boolean = false) {
        PARTIAL_DONE("COMPLETED", 1, 0),
        WAITING("REQUESTED", 0, QUANTITY_B),
        REJECTED("REJECTED", 0, QUANTITY_B),
        ALL_OF_B_DONE("COMPLETED", 0, QUANTITY_B),
        FULL_DONE("COMPLETED", QUANTITY_A, QUANTITY_B, full = true),
        FULL_WAITING("REQUESTED", QUANTITY_A, QUANTITY_B, full = true)
    }

    data class Situation(
        val number: Int,
        val order: String,
        val payment: String?,
        val refunds: List<RecordedRefund>,
        val shipping: String?,
        val stock: Stock
    ) {
        val state = State(order, refunds.map { it.status }, shipping)
    }

    data class State(val order: String, val refunds: List<String>, val shipping: String?) {
        fun order(status: String) = copy(order = status)
        fun shipping(status: String) = copy(shipping = status)
        fun closed(status: String) = copy(order = status, shipping = if (shipping == "PREPARING") "CANCELLED" else shipping)
        fun answered(status: String) = copy(refunds = refunds.map { if (it == "REQUESTED") status else it })
        fun added(status: String) = copy(refunds = refunds + status)
    }

    data class Outcome(
        val codes: List<String?>,
        val state: State,
        val stockRestored: Boolean,
        val sent: List<String>,
        val moneyReturned: Int
    )

    class Step(val event: Event, val code: String? = null)

    class Row(
        val cell: String,
        val situations: List<Situation>,
        val steps: List<Step>,
        val overlapped: Boolean,
        private val stockRestored: Boolean,
        private val sent: List<String>,
        private val moneyReturned: Int,
        private val end: State.() -> State
    ) {
        fun expected(situation: Situation) = Outcome(steps.map { it.code }, situation.state.end(), stockRestored, sent, moneyReturned)
    }

    companion object {
        private const val SELLER_ID = 5L
        private const val OTHER_SELLER_ID = 6L
        private const val ADMIN_ID = 1L
        private const val QUANTITY_A = 3
        private const val QUANTITY_B = 2
        private const val TRANSACTION_ID = "txn-table-1"

        private const val CANCEL_ASKED = "PaymentCancellationRequested"
        private const val REVERSAL_ASKED = "PaymentReversalRequested"
        private const val REFUND_DONE = "RefundCompleted"

        private val WAITING_FOR_SHIPMENT = listOf(null, "PREPARING", "CANCELLED", "FAILED")
        private val NOT_MOVING = listOf(null, "CANCELLED", "FAILED")
        private val NO_REFUND = listOf(emptyList<RecordedRefund>())
        private val ONLY_WAITING = listOf(listOf(RecordedRefund.WAITING))
        private val PARTIAL = listOf(listOf(RecordedRefund.PARTIAL_DONE), listOf(RecordedRefund.PARTIAL_DONE, RecordedRefund.WAITING))
        private val FULL = listOf(listOf(RecordedRefund.FULL_DONE))

        private val SITUATIONS: List<Situation> = listOf(
            situations(1, "PAYING", listOf(null, "FAILED"), NO_REFUND, listOf(null), Stock.NO_SAGA),
            situations(2, "PAYING", listOf("PENDING"), NO_REFUND, listOf(null), Stock.NO_SAGA),
            situations(3, "PAYING", listOf("SUCCESS"), NO_REFUND, listOf(null), Stock.NO_SAGA),
            situations(4, "PAYING", listOf("CANCELLED"), NO_REFUND, listOf(null), Stock.NO_SAGA),
            situations(5, "PAID", listOf("SUCCESS"), NO_REFUND, listOf(null, "PREPARING", "CANCELLED"), Stock.WAITING),
            situations(6, "PAID", listOf("SUCCESS"), NO_REFUND, listOf(null, "PREPARING", "CANCELLED")),
            situations(7, "PAID", listOf("CANCELLED"), NO_REFUND, WAITING_FOR_SHIPMENT),
            situations(8, "PAID", listOf("SUCCESS"), ONLY_WAITING, WAITING_FOR_SHIPMENT),
            situations(9, "PAID", listOf("SUCCESS"), PARTIAL, WAITING_FOR_SHIPMENT),
            situations(10, "PAID", listOf("SUCCESS", "REFUNDED"), FULL, WAITING_FOR_SHIPMENT),
            situations(11, "PAID", listOf("SUCCESS"), NO_REFUND, listOf("FAILED")),
            situations(12, "SHIPPED", listOf("SUCCESS"), NO_REFUND, listOf("IN_TRANSIT")),
            situations(13, "SHIPPED", listOf("SUCCESS"), ONLY_WAITING + PARTIAL, listOf("IN_TRANSIT")),
            situations(14, "SHIPPED", listOf("SUCCESS", "REFUNDED"), FULL, listOf("IN_TRANSIT")),
            situations(15, "SHIPPED", listOf("CANCELLED"), NO_REFUND, listOf("IN_TRANSIT")),
            situations(15, "DELIVERED", listOf("CANCELLED"), NO_REFUND, listOf("DELIVERED")),
            situations(16, "DELIVERED", listOf("SUCCESS"), NO_REFUND, listOf("DELIVERED")),
            situations(17, "DELIVERED", listOf("SUCCESS"), ONLY_WAITING + PARTIAL, listOf("DELIVERED")),
            situations(18, "DELIVERED", listOf("SUCCESS", "REFUNDED"), FULL, listOf("DELIVERED")),
            situations(19, "CANCEL_REQUESTED", listOf("SUCCESS", "CANCELLED"), NO_REFUND, NOT_MOVING),
            situations(20, "CANCEL_FAILED", listOf("SUCCESS", "CANCELLED"), NO_REFUND, NOT_MOVING),
            situations(21, "CANCELLED", listOf(null, "FAILED"), NO_REFUND, listOf(null), Stock.NO_SAGA),
            situations(21, "CANCELLED", listOf("CANCELLED"), NO_REFUND + ONLY_WAITING, NOT_MOVING, Stock.NO_SAGA),
            situations(22, "CANCELLED", listOf("PENDING"), NO_REFUND, listOf(null), Stock.NO_SAGA),
            situations(22, "CANCELLED", listOf("SUCCESS"), NO_REFUND + ONLY_WAITING, NOT_MOVING, Stock.NO_SAGA),
            situations(23, "REFUNDED", listOf("REFUNDED"), FULL, NOT_MOVING + "DELIVERED"),
            situations(24, "REFUNDED", listOf("REFUNDED"), FULL, listOf("IN_TRANSIT"))
        ).flatten()

        private val ROWS: List<Row> = listOf(
            row("R-04", at(3), +Event.PAYMENT_COMPLETED) { order("PAID") },
            row(
                "R-05", at(4), +Event.PAYMENT_COMPLETED, +Event.REGISTER, Event.START refused "SHP008", +Event.PAYMENT_CANCELLED, stock = true
            ) { order("CANCELLED").shipping("CANCELLED") },
            row("R-06", at(5..20) + at(23, 24), +Event.PAYMENT_COMPLETED),
            row("R-07", at(21, 22), +Event.PAYMENT_COMPLETED, sent = listOf(CANCEL_ASKED)),
            row("R-07", at(21) + at(22).paid("PENDING"), +Event.PAYMENT_COMPLETED, +Event.TIME_PASSES, sent = listOf(CANCEL_ASKED)),
            row(
                "R-07", at(22).paid("SUCCESS"), +Event.PAYMENT_COMPLETED, +Event.TIME_PASSES, sent = listOf(CANCEL_ASKED), moneyReturned = 1
            ),

            row("R-08", at(1), +Event.CANCEL, stock = true) { order("CANCELLED") },
            row("R-08", at(1).map { it.copy(order = "CREATED") }, +Event.CANCEL, stock = true) { order("CANCELLED") },
            row("R-09", at(2), +Event.CANCEL, stock = true) { order("CANCELLED") },
            row("R-10", at(3), +Event.CANCEL, stock = true, moneyReturned = 1) { order("CANCELLED") },
            row("R-10", at(4), +Event.CANCEL, stock = true) { order("CANCELLED") },
            row("R-11", at(5, 6, 11), +Event.CANCEL, sent = listOf(CANCEL_ASKED)) { closed("CANCEL_REQUESTED") },
            row("R-12", at(7), +Event.CANCEL, sent = listOf(CANCEL_ASKED)) { closed("CANCEL_REQUESTED") },
            row("R-13", at(8), +Event.CANCEL, sent = listOf(CANCEL_ASKED)) { closed("CANCEL_REQUESTED").answered("REJECTED:주문 취소") },
            row(
                "R-13 취소가 실패하면 닫은 신청은 그대로이고 다시 취소할 수 있다", at(8),
                +Event.CANCEL, +Event.CANCEL_FAILED, Event.REQUEST refused "RFD005", +Event.CANCEL, +Event.CANCEL_DONE,
                stock = true, sent = listOf(CANCEL_ASKED, CANCEL_ASKED)
            ) { closed("CANCELLED").answered("REJECTED:주문 취소") },
            row("R-14", at(9, 10), Event.CANCEL refused "ORD012"),
            row("R-15", at(12..18), Event.CANCEL refused "ORD003"),
            row("R-16", at(19), Event.CANCEL refused "ORD003"),
            row("R-17", at(20), +Event.CANCEL, sent = listOf(CANCEL_ASKED)) { order("CANCEL_REQUESTED") },
            row("R-18", at(21..24), Event.CANCEL refused "ORD003"),

            row("R-24", at(4), +Event.PAYMENT_CANCELLED, stock = true) { order("CANCELLED") },
            row("R-25", at(7) + at(20).paid("CANCELLED"), +Event.PAYMENT_CANCELLED, stock = true) { closed("CANCELLED") },
            row("R-26", at(19), +Event.PAYMENT_CANCELLED),
            row("R-27", at(15), +Event.PAYMENT_CANCELLED),
            row("R-28", at(21..24), +Event.PAYMENT_CANCELLED),

            row("R-29", at(19, 20), +Event.CANCEL_DONE, stock = true) { order("CANCELLED") },
            row("R-30", at(19).paid("SUCCESS"), +Event.CANCEL_FAILED) { order("CANCEL_FAILED") },
            row("R-30", at(19).paid("CANCELLED"), +Event.CANCEL_FAILED, stock = true) { order("CANCELLED") },
            row("R-31", at(20), +Event.CANCEL_FAILED),
            row("R-32", at(22).paid("SUCCESS"), +Event.CANCEL_FAILED, +Event.TIME_PASSES, moneyReturned = 1),
            row("R-32", at(22).paid("PENDING"), +Event.CANCEL_FAILED, +Event.TIME_PASSES),
            row("R-33", at(1..18) + at(21..24), +Event.CANCEL_DONE, +Event.TIME_PASSES),
            row("R-33", at(1..18) + at(21, 23, 24), +Event.CANCEL_FAILED, +Event.TIME_PASSES),

            row("R-34", at(1, 2, 4), +Event.ORDER_TIMEOUT, stock = true) { order("CANCELLED") },
            row("R-35", at(3), +Event.ORDER_TIMEOUT),
            row("R-37", at(19).paid("CANCELLED"), +Event.ORDER_TIMEOUT, stock = true) { order("CANCELLED") },
            row("R-37", at(19).paid("SUCCESS"), +Event.ORDER_TIMEOUT, sent = listOf(CANCEL_ASKED)),
            row("R-37", at(19).paid("SUCCESS"), +Event.ORDER_TIMEOUT_AFTER_RETRIES) { order("CANCEL_FAILED") },
            row("R-38", at(5) + at(8).stock(Stock.WAITING), +Event.FIVE_MINUTES_PASS, +Event.TIME_PASSES),
            row(
                "R-39", at(12, 16, 20).stock(Stock.WAITING) + at(13, 17).stock(Stock.WAITING),
                +Event.FIVE_MINUTES_PASS, +Event.STOCK_LIMIT, +Event.TIME_PASSES
            ),
            row("R-103", at(5).shipping(null), +Event.FIVE_MINUTES_PASS, +Event.STOCK_RESENT, +Event.REQUEST, sent = listOf(REFUND_DONE)) { added("COMPLETED") },
            row("R-103", at(5) + at(8).stock(Stock.WAITING), +Event.STOCK_RESENT, +Event.STOCK_LIMIT, +Event.TIME_PASSES),
            row("R-104", at(5) + at(8).stock(Stock.WAITING), +Event.STOCK_LIMIT, stock = true, sent = listOf(REVERSAL_ASKED)) { closed("CANCELLED") },
            row(
                "R-104", at(5) + at(8).stock(Stock.WAITING), +Event.STOCK_LIMIT, +Event.TIME_PASSES,
                stock = true, sent = listOf(REVERSAL_ASKED), moneyReturned = 1
            ) { closed("CANCELLED") },

            row("R-40", at(5).shipping(null), +Event.PAYMENT_COMPLETED, +Event.REQUEST, sent = listOf(REFUND_DONE)) { added("COMPLETED") },
            row("R-41", at(5) + at(8).stock(Stock.WAITING), +Event.STOCK_REFUSED, stock = true, sent = listOf(REVERSAL_ASKED)) { closed("CANCELLED") },
            row(
                "R-41", at(5) + at(8).stock(Stock.WAITING), +Event.STOCK_REFUSED, +Event.TIME_PASSES,
                stock = true, sent = listOf(REVERSAL_ASKED), moneyReturned = 1
            ) { closed("CANCELLED") },
            row(
                "R-41", at(5) + at(8).stock(Stock.WAITING), +Event.STOCK_RESENT_AND_REFUSED, +Event.STOCK_REFUSED, +Event.TIME_PASSES,
                stock = true, sent = listOf(REVERSAL_ASKED), moneyReturned = 1
            ) { closed("CANCELLED") },
            row("R-42", at(12, 13, 15, 16, 17, 20).stock(Stock.WAITING), +Event.STOCK_RESENT_AND_REFUSED, +Event.STOCK_LIMIT, +Event.TIME_PASSES),
            row("R-42", at(12, 13, 15, 16, 17, 20).stock(Stock.WAITING), +Event.STOCK_REFUSED, +Event.TIME_PASSES),
            row("R-43", at(9, 10, 14, 18, 19) + at(21..24), +Event.STOCK_REFUSED, +Event.TIME_PASSES),

            row("R-44", at(6, 8, 9).shipping(null, "PREPARING"), +Event.REQUEST, sent = listOf(REFUND_DONE)) { added("COMPLETED") },
            row("R-44", at(6).shipping(null, "PREPARING"), +Event.REQUEST_WHOLE_ORDER, sent = listOf(REFUND_DONE)) { added("COMPLETED") },
            row("R-45", at(6, 8, 9).shipping(null, "PREPARING"), +Event.REQUEST_DEFECT) { added("REQUESTED") },
            row("R-46", at(6, 8, 9, 11).shipping("CANCELLED", "FAILED"), +Event.REQUEST) { added("REQUESTED") },
            row("R-47", at(5) + at(8).stock(Stock.WAITING), Event.REQUEST refused "RFD019"),
            row("R-47", (at(12, 16) + at(13, 17).refunded(RecordedRefund.WAITING)).stock(Stock.WAITING), Event.REQUEST refused "RFD020"),
            row("R-48", at(8, 9, 13, 17).filter { RecordedRefund.WAITING in it.refunds }, Event.REQUEST_ALL_OF_B refused "RFD004"),
            row("R-49", at(10, 14, 18).paid("SUCCESS"), Event.REQUEST refused "RFD008"),
            row("R-49", at(10, 14, 18).paid("REFUNDED"), Event.REQUEST refused "RFD006"),
            row("R-50", at(12, 13), +Event.REQUEST) { added("REQUESTED") },
            row("R-51", at(16, 17), +Event.REQUEST) { added("REQUESTED") },
            row("R-52", at(16, 17), Event.REQUEST_LATE refused "RFD011"),
            row("R-52", at(16, 17), Event.REQUEST_DEFECT_LATE refused "RFD012"),
            row("R-53", at(7, 15), Event.REQUEST refused "RFD006"),
            row("R-54", (at(1..4) + at(19..24)).paid(null), Event.REQUEST refused "RFD009"),
            row("R-54", (at(1..4) + at(19..24)).paid("SUCCESS"), Event.REQUEST refused "RFD005"),
            row("R-54", (at(1..4) + at(19..24)).paid("PENDING", "FAILED", "CANCELLED", "REFUNDED"), Event.REQUEST refused "RFD006"),

            row("R-55", at(8, 9).waiting(), +Event.APPROVE, sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("R-56", at(13).waiting(), +Event.APPROVE, sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("R-57", at(17).waiting(), +Event.APPROVE, sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("R-58", at(8, 13, 17).refunded(RecordedRefund.WAITING).stock(Stock.WAITING), Event.APPROVE refused "RFD021"),
            row("R-59", at(21, 22).waiting(), Event.APPROVE refused "RFD022"),
            row("R-60", at(7, 15).withWaiting(), +Event.APPROVE, sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("R-61", at(9).refunded(RecordedRefund.PARTIAL_DONE) + at(10, 14, 18, 23, 24), Event.APPROVE refused "RFD003"),
            row("R-61", at(6).map { it.copy(refunds = listOf(RecordedRefund.REJECTED)) }, Event.APPROVE refused "RFD003"),
            row("R-62", at(8, 9, 13, 17).waiting(), +Event.APPROVE_AS_ADMIN, sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("R-62", at(8, 9, 13, 17).waiting(), +Event.REJECT_AS_ADMIN) { answered("REJECTED:첫 사유") },

            row("R-63", at(8, 9, 13, 17).waiting(), +Event.REJECT, +Event.REQUEST_ALL_OF_B) { answered("REJECTED:첫 사유").added("REQUESTED") },
            row("R-64", at(7, 15).withWaiting() + at(21, 22).waiting(), +Event.REJECT) { answered("REJECTED:첫 사유") },
            row("R-65", at(9).refunded(RecordedRefund.PARTIAL_DONE) + at(10, 14, 18, 23, 24), Event.REJECT refused "RFD003"),

            row("R-66", at(5, 6, 9).notPreparing(), +Event.REGISTER) { shipping("PREPARING") },
            row("R-67", at(8).notPreparing(), +Event.REGISTER) { shipping("PREPARING") },
            row("R-68", at(11), +Event.REGISTER) { shipping("PREPARING") },
            row("R-69", at(10), Event.REGISTER refused "SHP007"),
            row("R-70", at(7).notPreparing(), +Event.REGISTER) { shipping("PREPARING") },
            row("R-71", at(5..9).shipping("PREPARING"), Event.REGISTER refused "SHP002"),
            row("R-72", at(1..4) + at(12..24), Event.REGISTER refused "ORD003"),

            row("R-73", at(6, 8, 9).shipping("PREPARING"), +Event.START) { order("SHIPPED").shipping("IN_TRANSIT") },
            row("R-73", at(11), +Event.REGISTER, +Event.START) { order("SHIPPED").shipping("IN_TRANSIT") },
            row("R-74", at(7).shipping("PREPARING"), Event.START refused "SHP008"),
            row("R-74", at(7).shipping("PREPARING").stock(Stock.WAITING), Event.START refused "SHP008"),
            row("R-75", at(6, 8, 9).shipping("PREPARING"), Event.START_WITHOUT_PAYMENT_ANSWER refused "SHP009"),
            row("R-76", at(10).shipping("PREPARING"), Event.START refused "SHP007"),
            row("R-76", at(10).shipping("PREPARING").stock(Stock.WAITING), Event.START refused "SHP007"),
            row("R-77", at(5).shipping("PREPARING").stock(Stock.TIMEOUT_CLAIMED), Event.START refused "SHP010"),
            row("R-105", (at(5) + at(8).stock(Stock.WAITING)).shipping("PREPARING"), Event.START refused "SHP010"),
            row(
                "R-105", (at(5) + at(8).stock(Stock.WAITING)).shipping("PREPARING"), Event.START_WITHOUT_PAYMENT_ANSWER refused "SHP010"
            ),
            row(
                "R-105", (at(5) + at(8).stock(Stock.WAITING)).shipping("PREPARING"),
                Event.START refused "SHP010", +Event.STOCK_RESENT, +Event.START
            ) { order("SHIPPED").shipping("IN_TRANSIT") },
            row(
                "R-106", at(12).stock(Stock.WAITING),
                +Event.FAIL_SHIPPING, +Event.REGISTER, Event.START refused "SHP010", +Event.STOCK_RESENT, +Event.START
            ),
            row(
                "R-106", at(12).stock(Stock.WAITING),
                +Event.FAIL_SHIPPING, +Event.REGISTER, Event.START refused "SHP010", +Event.STOCK_REFUSED, +Event.TIME_PASSES,
                stock = true, sent = listOf(REVERSAL_ASKED), moneyReturned = 1
            ) { order("CANCELLED").shipping("CANCELLED") },
            row(
                "R-106", at(12).stock(Stock.WAITING), +Event.FAIL_SHIPPING, +Event.STOCK_REFUSED,
                stock = true, sent = listOf(REVERSAL_ASKED)
            ) { order("CANCELLED").shipping("FAILED") },
            row("R-78", SITUATIONS.shipping(null), Event.START refused "SHP001"),
            row("R-78", SITUATIONS.shipped().notPreparing(), Event.START refused "SHP003"),

            row("R-79", at(12, 13), +Event.DELIVER) { order("DELIVERED").shipping("DELIVERED") },
            row("R-80", at(14), +Event.DELIVER) { order("DELIVERED").shipping("DELIVERED") },
            row("R-80", at(14), +Event.DELIVER, +Event.CLOSE) { order("REFUNDED").shipping("DELIVERED") },
            row("R-81", at(24), +Event.DELIVER) { shipping("DELIVERED") },
            row("R-82", at(15).shipping("IN_TRANSIT"), +Event.DELIVER) { order("DELIVERED").shipping("DELIVERED") },
            row("R-83", SITUATIONS.shipping(null), Event.DELIVER refused "SHP001"),
            row("R-83", SITUATIONS.shipped().notMoving(), Event.DELIVER refused "SHP003"),

            row("R-84", at(12, 13), +Event.FAIL_SHIPPING) { order("PAID").shipping("FAILED") },
            row("R-85", at(14), +Event.FAIL_SHIPPING, Event.REGISTER refused "SHP007", +Event.CLOSE) { order("REFUNDED").shipping("FAILED") },
            row("R-86", at(24), +Event.FAIL_SHIPPING) { shipping("FAILED") },
            row(
                "R-87", at(15).shipping("IN_TRANSIT"), +Event.FAIL_SHIPPING, +Event.REGISTER, Event.START refused "SHP008"
            ) { order("PAID").shipping("PREPARING") },
            row("R-88", SITUATIONS.shipping(null), Event.FAIL_SHIPPING refused "SHP001"),
            row("R-88", SITUATIONS.shipped().notMoving(), Event.FAIL_SHIPPING refused "SHP003"),

            row("R-89", at(5..10).shipping("PREPARING"), +Event.CANCEL_SHIPPING) { shipping("CANCELLED") },
            row("R-89", at(5..9).shipping("PREPARING"), +Event.CANCEL_SHIPPING, +Event.REGISTER),
            row("R-90", SITUATIONS.shipping(null), Event.CANCEL_SHIPPING refused "SHP001"),
            row("R-90", SITUATIONS.shipped().notPreparing(), Event.CANCEL_SHIPPING refused "SHP003"),

            row("R-95", at(10, 14, 18), +Event.CLOSE) { closed("REFUNDED") },
            row("R-96", at(21..24), +Event.CLOSE),
            row("R-97", at(5..9) + at(11..13) + at(15..17), Event.CLOSE refused "RFD014"),
            row("R-98", at(1..4) + at(19, 20), Event.CLOSE refused "RFD014"),
            row("R-98", at(1).map { it.copy(order = "CREATED") }, Event.CLOSE refused "RFD014"),

            row("R-101", at(3), +Event.PAYMENT_COMPLETED, +Event.PAYMENT_COMPLETED) { order("PAID") },
            row("R-101", at(7), +Event.PAYMENT_CANCELLED, +Event.PAYMENT_CANCELLED, stock = true) { closed("CANCELLED") },
            row("R-101", at(19), +Event.CANCEL_DONE, +Event.CANCEL_DONE, stock = true) { order("CANCELLED") },
            row("R-101", at(19).paid("SUCCESS"), +Event.CANCEL_FAILED, +Event.CANCEL_FAILED) { order("CANCEL_FAILED") },

            row("P-05 가", at(3), +Event.PAYMENT_COMPLETED, +Event.CANCEL, sent = listOf(CANCEL_ASKED)) { order("CANCEL_REQUESTED") },
            row(
                "P-05 나", at(3), +Event.CANCEL, +Event.PAYMENT_COMPLETED, +Event.TIME_PASSES,
                stock = true, sent = listOf(CANCEL_ASKED), moneyReturned = 1
            ) { order("CANCELLED") },
            row("P-06 가", at(3), +Event.PAYMENT_COMPLETED, +Event.ORDER_TIMEOUT) { order("PAID") },
            row("P-06 나", at(3), +Event.ORDER_TIMEOUT, +Event.PAYMENT_COMPLETED) { order("PAID") },
            row("P-08 가", at(4), +Event.PAYMENT_COMPLETED, +Event.PAYMENT_CANCELLED, stock = true) { order("CANCELLED") },
            row(
                "P-08 나", at(4), +Event.PAYMENT_CANCELLED, +Event.PAYMENT_COMPLETED, stock = true, sent = listOf(CANCEL_ASKED)
            ) { order("CANCELLED") },

            row("P-14 가", at(7).shipping(null), +Event.PAYMENT_CANCELLED, Event.REGISTER refused "ORD003", stock = true) { order("CANCELLED") },
            row("P-14 나", at(7).shipping(null), +Event.REGISTER, +Event.PAYMENT_CANCELLED, stock = true) { order("CANCELLED").shipping("CANCELLED") },
            row("P-15 가", at(7).shipping("PREPARING"), +Event.PAYMENT_CANCELLED, Event.START refused "SHP003", stock = true) { closed("CANCELLED") },
            row("P-15 나", at(7).shipping("PREPARING"), Event.START refused "SHP008", +Event.PAYMENT_CANCELLED, stock = true) { closed("CANCELLED") },
            row("P-16 가", at(7), +Event.PAYMENT_CANCELLED, Event.CANCEL refused "ORD003", stock = true) { closed("CANCELLED") },
            row(
                "P-16 나", at(7), +Event.CANCEL, +Event.PAYMENT_CANCELLED, +Event.CANCEL_DONE, stock = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCELLED") },
            row("P-17 가", at(7).stock(Stock.WAITING), +Event.PAYMENT_CANCELLED, +Event.STOCK_LIMIT, stock = true) { closed("CANCELLED") },
            row("P-17 가", at(7).stock(Stock.WAITING), +Event.PAYMENT_CANCELLED, +Event.STOCK_REFUSED, stock = true) { closed("CANCELLED") },
            row(
                "P-17 나", at(7).stock(Stock.WAITING), +Event.STOCK_LIMIT, +Event.PAYMENT_CANCELLED, stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row(
                "P-17 나", at(7).stock(Stock.WAITING), +Event.STOCK_REFUSED, +Event.PAYMENT_CANCELLED, stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row("P-18 가", at(7), +Event.PAYMENT_CANCELLED, Event.REQUEST refused "RFD006", stock = true) { closed("CANCELLED") },
            row(
                "P-18 가", at(7).withWaiting(), +Event.PAYMENT_CANCELLED, Event.APPROVE refused "RFD022", +Event.REJECT, stock = true
            ) { closed("CANCELLED").answered("REJECTED:첫 사유") },
            row(
                "P-18 나", at(7).withWaiting(), +Event.APPROVE, +Event.PAYMENT_CANCELLED, stock = true, sent = listOf(REFUND_DONE)
            ) { closed("CANCELLED").answered("COMPLETED") },

            row("P-20", at(6), +Event.CANCEL, Event.CANCEL refused "ORD003", sent = listOf(CANCEL_ASKED)) { closed("CANCEL_REQUESTED") },
            row(
                "P-21 가", at(5), +Event.CANCEL, +Event.PAYMENT_COMPLETED, +Event.CANCEL_DONE, stock = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCELLED") },
            row(
                "P-21 나", at(5), +Event.PAYMENT_COMPLETED, +Event.CANCEL, +Event.CANCEL_DONE, stock = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCELLED") },
            row("P-22 가", at(5), +Event.CANCEL, +Event.STOCK_LIMIT, sent = listOf(CANCEL_ASKED)) { closed("CANCEL_REQUESTED") },
            row(
                "P-22 나", at(5), +Event.STOCK_LIMIT, Event.CANCEL refused "ORD003", stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row("P-23 가", at(6), +Event.CANCEL, Event.REQUEST refused "RFD005", sent = listOf(CANCEL_ASKED)) { closed("CANCEL_REQUESTED") },
            row(
                "P-23 나, 기다리는 신청", at(6), +Event.REQUEST_DEFECT, +Event.CANCEL, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").added("REJECTED:주문 취소") },
            row(
                "P-23 나, 끝난 환불", at(6).shipping(null, "PREPARING"), +Event.REQUEST, Event.CANCEL refused "ORD012", sent = listOf(REFUND_DONE)
            ) { added("COMPLETED") },
            row(
                "P-24 가", at(8), +Event.CANCEL, Event.APPROVE refused "RFD003", sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").answered("REJECTED:주문 취소") },
            row(
                "P-23 겹침, 취소가 먼저", at(6), +Event.CANCEL, Event.REQUEST_DEFECT refused "RFD005", overlapped = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED") },
            row(
                "P-23 겹침, 신청이 먼저", at(6), +Event.REQUEST_DEFECT, +Event.CANCEL, overlapped = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").added("REJECTED:주문 취소") },
            row(
                "P-24 겹침, 취소가 먼저", at(8), +Event.CANCEL, Event.APPROVE refused "RFD003", overlapped = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").answered("REJECTED:주문 취소") },
            row(
                "P-24 겹침, 승인이 먼저", at(8), +Event.APPROVE, Event.CANCEL refused "ORD012", overlapped = true, sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED") },
            row("P-24 나", at(8), +Event.APPROVE, Event.CANCEL refused "ORD012", sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row(
                "P-25 가", at(8), +Event.CANCEL, Event.REJECT refused "RFD003", sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").answered("REJECTED:주문 취소") },
            row(
                "P-25 나", at(8), +Event.REJECT, +Event.CANCEL, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").answered("REJECTED:첫 사유") },
            row(
                "P-25 겹침, 취소가 먼저", at(8), +Event.CANCEL, Event.REJECT refused "RFD003", overlapped = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").answered("REJECTED:주문 취소") },
            row(
                "P-25 겹침, 거절이 먼저", at(8), +Event.REJECT, +Event.CANCEL, overlapped = true, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED").answered("REJECTED:첫 사유") },
            row(
                "P-26 가", at(6).shipping(null), +Event.CANCEL, Event.REGISTER refused "ORD003", sent = listOf(CANCEL_ASKED)
            ) { order("CANCEL_REQUESTED") },
            row(
                "P-26 나", at(6).shipping(null), +Event.REGISTER, +Event.CANCEL, sent = listOf(CANCEL_ASKED)
            ) { order("CANCEL_REQUESTED").shipping("CANCELLED") },
            row(
                "P-27 가", at(6).shipping("PREPARING"), +Event.CANCEL, Event.START refused "SHP003", sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED") },
            row("P-27 나", at(6).shipping("PREPARING"), +Event.START, Event.CANCEL refused "ORD003") { order("SHIPPED").shipping("IN_TRANSIT") },
            row("P-28 가", at(12), Event.CANCEL refused "ORD003", +Event.DELIVER) { order("DELIVERED").shipping("DELIVERED") },
            row("P-28 가", at(12), Event.CANCEL refused "ORD003", +Event.FAIL_SHIPPING) { order("PAID").shipping("FAILED") },
            row("P-28 나", at(12), +Event.DELIVER, Event.CANCEL refused "ORD003") { order("DELIVERED").shipping("DELIVERED") },
            row(
                "P-28 나", at(12), +Event.FAIL_SHIPPING, +Event.CANCEL, sent = listOf(CANCEL_ASKED)
            ) { order("CANCEL_REQUESTED").shipping("FAILED") },
            row(
                "P-28 나", at(6).shipping("PREPARING"), +Event.CANCEL_SHIPPING, +Event.CANCEL, sent = listOf(CANCEL_ASKED)
            ) { closed("CANCEL_REQUESTED") },
            row("P-29 가", at(19), +Event.CANCEL_DONE, +Event.ORDER_TIMEOUT, stock = true) { order("CANCELLED") },
            row(
                "P-29 나", at(19).paid("SUCCESS"), +Event.ORDER_TIMEOUT, +Event.CANCEL_DONE, stock = true, sent = listOf(CANCEL_ASKED)
            ) { order("CANCELLED") },
            row("P-30 가", at(19), +Event.CANCEL_DONE, +Event.CANCEL_FAILED, stock = true) { order("CANCELLED") },
            row("P-30 나", at(19), +Event.CANCEL_FAILED, +Event.CANCEL_DONE, stock = true) { order("CANCELLED") },

            row(
                "P-31 가", at(22).paid("SUCCESS"), +Event.PAYMENT_COMPLETED, +Event.CANCEL_FAILED, +Event.CANCEL_FAILED, +Event.TIME_PASSES,
                sent = listOf(CANCEL_ASKED), moneyReturned = 1
            ),
            row(
                "P-31 나", at(22).paid("SUCCESS"), +Event.PAYMENT_COMPLETED, +Event.TIME_PASSES, +Event.CANCEL_FAILED, +Event.TIME_PASSES,
                sent = listOf(CANCEL_ASKED), moneyReturned = 1
            ),

            row("P-32 가", at(5), +Event.PAYMENT_COMPLETED, +Event.STOCK_LIMIT),
            row(
                "P-32 나", at(5), +Event.STOCK_LIMIT, +Event.PAYMENT_COMPLETED, stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row(
                "P-33 가", at(5).shipping(null), +Event.STOCK_REFUSED, Event.REGISTER refused "ORD003", stock = true, sent = listOf(REVERSAL_ASKED)
            ) { order("CANCELLED") },
            row(
                "P-33 가", at(5).shipping("PREPARING"), +Event.STOCK_REFUSED, Event.START refused "SHP003",
                stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row(
                "P-33 나", at(5).shipping("PREPARING"), Event.START refused "SHP010", +Event.STOCK_REFUSED,
                stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row("P-33 겹침, 확정이 먼저", at(5).shipping("PREPARING"), +Event.STOCK_RESENT, +Event.START, overlapped = true) {
                order("SHIPPED").shipping("IN_TRANSIT")
            },
            row(
                "P-33 겹침, 시작이 먼저", at(5).shipping("PREPARING"), Event.START refused "SHP010", +Event.STOCK_RESENT, overlapped = true
            ),
            row("P-34 가", at(5), +Event.PAYMENT_COMPLETED, +Event.REQUEST_DEFECT) { added("REQUESTED") },
            row("P-34 나", at(5), Event.REQUEST refused "RFD019", +Event.PAYMENT_COMPLETED),
            row(
                "P-35 가", at(5).shipping(null), +Event.STOCK_LIMIT, Event.REGISTER refused "ORD003", stock = true, sent = listOf(REVERSAL_ASKED)
            ) { order("CANCELLED") },
            row(
                "P-35 나", at(5).shipping(null), +Event.REGISTER, +Event.STOCK_LIMIT, stock = true, sent = listOf(REVERSAL_ASKED)
            ) { order("CANCELLED").shipping("CANCELLED") },
            row(
                "P-35 나", at(5).shipping("PREPARING"), Event.START refused "SHP010", +Event.STOCK_LIMIT,
                stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED") },
            row(
                "P-36 가", at(8).stock(Stock.WAITING), +Event.STOCK_LIMIT, Event.APPROVE refused "RFD022", +Event.REJECT,
                stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED").answered("REJECTED:첫 사유") },
            row(
                "P-36 나", at(8).stock(Stock.WAITING), Event.APPROVE refused "RFD021", +Event.REJECT, +Event.STOCK_LIMIT,
                stock = true, sent = listOf(REVERSAL_ASKED)
            ) { closed("CANCELLED").answered("REJECTED:첫 사유") },

            row("P-37", at(6), +Event.REQUEST_ALL_OF_B, Event.REQUEST_ALL_OF_B refused "RFD004") { added("REQUESTED") },
            row("P-37", at(6), +Event.REQUEST_ALL_OF_B, +Event.REQUEST_DEFECT) { added("REQUESTED").added("REQUESTED") },
            row(
                "P-38 가", at(8).shipping(null), +Event.REQUEST_ALL_OF_A, Event.CLOSE refused "RFD014", +Event.APPROVE, +Event.CLOSE,
                sent = listOf(REFUND_DONE, REFUND_DONE)
            ) { order("REFUNDED").answered("COMPLETED").added("COMPLETED") },
            row(
                "P-38 나", at(8).shipping(null), +Event.APPROVE, Event.CLOSE refused "RFD014", +Event.REQUEST_ALL_OF_A, +Event.CLOSE,
                sent = listOf(REFUND_DONE, REFUND_DONE)
            ) { order("REFUNDED").answered("COMPLETED").added("COMPLETED") },
            row("P-39 가", at(8), Event.REQUEST_ALL_OF_B refused "RFD004", +Event.REJECT) { answered("REJECTED:첫 사유") },
            row("P-39 나", at(8), +Event.REJECT, +Event.REQUEST_ALL_OF_B) { answered("REJECTED:첫 사유").added("REQUESTED") },
            row(
                "P-39 겹침, 거절이 먼저", at(8), +Event.REJECT, +Event.REQUEST_ALL_OF_B, overlapped = true
            ) { answered("REJECTED:첫 사유").added("REQUESTED") },
            row("P-40", at(8), +Event.APPROVE, Event.APPROVE refused "RFD003", sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("P-41 가", at(8), +Event.APPROVE, Event.REJECT refused "RFD003", sent = listOf(REFUND_DONE)) { answered("COMPLETED") },
            row("P-41 나", at(8), +Event.REJECT, Event.APPROVE refused "RFD003") { answered("REJECTED:첫 사유") },
            row(
                "P-41 겹침, 승인이 먼저", at(8, 13, 17).waiting(), +Event.APPROVE, Event.REJECT refused "RFD003",
                overlapped = true, sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED") },
            row(
                "P-41 겹침, 거절이 먼저", at(8, 13, 17).waiting(), +Event.REJECT, Event.APPROVE refused "RFD003", overlapped = true
            ) { answered("REJECTED:첫 사유") },
            row("P-42", at(8), +Event.REJECT, Event.REJECT_AGAIN refused "RFD003") { answered("REJECTED:첫 사유") },
            row("P-42 겹침", at(8), +Event.REJECT, Event.REJECT_AGAIN refused "RFD003", overlapped = true) { answered("REJECTED:첫 사유") },

            row(
                "P-43 가", at(6).shipping(null), +Event.REQUEST_WHOLE_ORDER, Event.REGISTER refused "SHP007", sent = listOf(REFUND_DONE)
            ) { added("COMPLETED") },
            row(
                "P-43 가", at(6).shipping(null), +Event.REQUEST, +Event.REGISTER, sent = listOf(REFUND_DONE)
            ) { added("COMPLETED").shipping("PREPARING") },
            row(
                "P-43 나", at(6).shipping(null), +Event.REGISTER, +Event.REQUEST_WHOLE_ORDER, sent = listOf(REFUND_DONE)
            ) { added("COMPLETED").shipping("PREPARING") },
            row(
                "P-44 가", at(6).shipping("PREPARING"), +Event.REQUEST_WHOLE_ORDER, Event.START refused "SHP007", sent = listOf(REFUND_DONE)
            ) { added("COMPLETED") },
            row(
                "P-44 가", at(6).shipping("PREPARING"), +Event.REQUEST, +Event.START, sent = listOf(REFUND_DONE)
            ) { added("COMPLETED").order("SHIPPED").shipping("IN_TRANSIT") },
            row(
                "P-44 나", at(6).shipping("PREPARING"), +Event.START, +Event.REQUEST_WHOLE_ORDER
            ) { added("REQUESTED").order("SHIPPED").shipping("IN_TRANSIT") },
            row("P-45 가", at(12), +Event.REQUEST, +Event.DELIVER) { added("REQUESTED").order("DELIVERED").shipping("DELIVERED") },
            row("P-45 나", at(12), +Event.DELIVER, +Event.REQUEST) { added("REQUESTED").order("DELIVERED").shipping("DELIVERED") },
            row("P-45 나", at(12), +Event.FAIL_SHIPPING, +Event.REQUEST) { added("REQUESTED").order("PAID").shipping("FAILED") },
            row(
                "P-46 가", at(6).map { it.copy(refunds = listOf(RecordedRefund.FULL_WAITING)) },
                +Event.APPROVE, Event.REGISTER refused "SHP007", sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED") },
            row(
                "P-46 가", at(8).notPreparing(), +Event.APPROVE, +Event.REGISTER, sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED").shipping("PREPARING") },
            row(
                "P-46 나", at(8).notPreparing(), +Event.REGISTER, +Event.START, +Event.APPROVE, sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED").order("SHIPPED").shipping("IN_TRANSIT") },
            row(
                "P-47 가", at(13).waiting(), +Event.APPROVE, +Event.DELIVER, sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED").order("DELIVERED").shipping("DELIVERED") },
            row(
                "P-47 나", at(13).waiting(), +Event.FAIL_SHIPPING, +Event.APPROVE, sent = listOf(REFUND_DONE)
            ) { answered("COMPLETED").order("PAID").shipping("FAILED") },
            row("P-48", at(13).waiting(), +Event.REJECT, +Event.DELIVER) { answered("REJECTED:첫 사유").order("DELIVERED").shipping("DELIVERED") },
            row("P-48", at(13).waiting(), +Event.DELIVER, +Event.REJECT) { answered("REJECTED:첫 사유").order("DELIVERED").shipping("DELIVERED") },
            row("P-49 가", at(14), +Event.CLOSE, +Event.DELIVER) { order("REFUNDED").shipping("DELIVERED") },
            row("P-49 가", at(14), +Event.CLOSE, +Event.FAIL_SHIPPING) { order("REFUNDED").shipping("FAILED") },
            row("P-49 나", at(14), +Event.DELIVER, +Event.CLOSE) { order("REFUNDED").shipping("DELIVERED") },
            row("P-49 나", at(14), +Event.FAIL_SHIPPING, +Event.CLOSE) { order("REFUNDED").shipping("FAILED") },
            row("P-49 겹침, 닫기가 먼저", at(14), +Event.CLOSE, +Event.DELIVER, overlapped = true) { order("REFUNDED").shipping("DELIVERED") },
            row("P-49 겹침, 닫기가 먼저", at(14), +Event.CLOSE, +Event.FAIL_SHIPPING, overlapped = true) { order("REFUNDED").shipping("FAILED") },
            row("P-49 겹침, 배송이 먼저", at(14), +Event.DELIVER, +Event.CLOSE, overlapped = true) { order("REFUNDED").shipping("DELIVERED") },
            row("P-49 겹침, 배송이 먼저", at(14), +Event.FAIL_SHIPPING, +Event.CLOSE, overlapped = true) { order("REFUNDED").shipping("FAILED") },
            row("P-50 가", at(10), +Event.CLOSE, Event.REGISTER refused "ORD003") { closed("REFUNDED") },
            row(
                "P-50 가", at(10).shipping("PREPARING"), +Event.CLOSE, Event.START refused "SHP003", Event.CANCEL_SHIPPING refused "SHP003"
            ) { closed("REFUNDED") },
            row("P-50 나", at(10).shipping("PREPARING"), +Event.CANCEL_SHIPPING, +Event.CLOSE) { closed("REFUNDED") },
            row("P-51", at(10, 14, 18), +Event.CLOSE, +Event.CLOSE) { closed("REFUNDED") },
            row("P-52 가", at(10), +Event.CLOSE, Event.CANCEL refused "ORD003") { closed("REFUNDED") },
            row("P-52 나", at(10), Event.CANCEL refused "ORD012", +Event.CLOSE) { closed("REFUNDED") },

            row("P-59", at(6).shipping(null), +Event.REGISTER, Event.REGISTER refused "SHP002") { shipping("PREPARING") },
            row("P-60", at(6).shipping("PREPARING"), +Event.START, Event.START refused "SHP003") { order("SHIPPED").shipping("IN_TRANSIT") },
            row(
                "P-60", at(6).shipping("PREPARING"), +Event.START, Event.CANCEL_SHIPPING refused "SHP003"
            ) { order("SHIPPED").shipping("IN_TRANSIT") },
            row("P-60", at(6).shipping("PREPARING"), +Event.CANCEL_SHIPPING, Event.START refused "SHP003") { shipping("CANCELLED") },
            row("P-60", at(12), +Event.DELIVER, Event.FAIL_SHIPPING refused "SHP003") { order("DELIVERED").shipping("DELIVERED") },
            row("P-60", at(12), +Event.FAIL_SHIPPING, Event.DELIVER refused "SHP003") { order("PAID").shipping("FAILED") }
        )

        private val CELL_NUMBER = Regex("^[RP]-\\d+")

        private val CELLS_OF_TABLE: Set<String> = ((1..106).map { "R-%02d".format(it) } + (1..61).map { "P-%02d".format(it) }).toSet()

        private val CELLS_WITH_SEVERAL_ROWS: Map<String, Int> = listOf(
            2 to listOf(
                "R-08", "R-10", "R-13", "R-30", "R-32", "R-33", "R-42", "R-44", "R-47", "R-49", "R-52",
                "R-61", "R-62", "R-73", "R-74", "R-76", "R-78", "R-80", "R-83", "R-88", "R-89", "R-90", "R-98", "R-103", "R-104", "P-05", "P-06",
                "P-08", "P-14", "P-15", "P-16", "P-21", "P-22", "P-26", "P-27", "P-29", "P-30", "P-31", "P-32",
                "P-34", "P-36", "P-37", "P-38", "P-42", "P-47", "P-48", "P-52"
            ),
            3 to listOf(
                "R-07", "R-37", "R-41", "R-54", "R-105", "R-106", "P-18", "P-35", "P-39", "P-43", "P-44", "P-45", "P-46", "P-50"
            ),
            4 to listOf(
                "R-101", "P-17", "P-24", "P-25", "P-41"
            ),
            5 to listOf(
                "P-23", "P-28", "P-33", "P-60"
            ),
            8 to listOf(
                "P-49"
            )
        ).flatMap { (count, cells) -> cells.map { it to count } }.toMap()

        private val CELLS_TESTED_ELSEWHERE: Map<String, String> = listOf(
            listOf("R-01", "R-02", "R-03") to "payment-service PaymentOrderCheckTest, PaymentDuplicateOrderMySqlIntegrationTest",
            listOf("R-19", "R-23") to "payment-service PaymentDirectCancelOrderStatusTest",
            listOf("R-20", "R-21", "R-22") to "payment-service PaymentCommandServiceImplTest",
            listOf("R-36", "P-04") to "payment-service StalePendingPaymentMySqlIntegrationTest",
            listOf("R-91", "R-92") to "payment-service RefundStockRestoreMySqlIntegrationTest, RefundLocalOperationServiceTest",
            listOf("R-93") to "payment-service RefundOfCancelledPaymentTest",
            listOf("R-94", "R-102") to "hoppingmall-dlq DLQBulkRetryMySqlTransactionTest, DLQMultiInstanceRetryTest",
            listOf("R-99") to StockRestorationMySqlIntegrationTest::class.java.simpleName,
            listOf("R-100") to StockRestoreAcrossEventsMySqlIntegrationTest::class.java.simpleName,
            listOf("P-01") to "payment-service PaymentDuplicateOrderMySqlIntegrationTest",
            listOf("P-02") to OrderPayingCancellationMySqlIntegrationTest::class.java.simpleName,
            listOf("P-03", "P-09", "P-10") to "payment-service PaymentCancelByOrderMySqlIntegrationTest",
            listOf("P-07", "P-11") to "payment-service PaymentDirectCancelOrderStatusTest",
            listOf("P-12", "P-55") to "payment-service RefundDuringPaymentCancelMySqlIntegrationTest",
            listOf("P-13") to PaidOrderCancelStockRestoreMySqlIntegrationTest::class.java.simpleName,
            listOf("P-19", "P-56") to "payment-service PointRefundBeforeEarnMySqlIntegrationTest",
            listOf("P-53") to "payment-service RefundCompletionConcurrentMySqlIntegrationTest",
            listOf("P-54") to "payment-service RefundPointReclaimMySqlIntegrationTest",
            listOf("P-57") to StockRestorationOverlapMySqlIntegrationTest::class.java.simpleName,
            listOf("P-58") to StockRestoreDeadLetterMySqlIntegrationTest::class.java.simpleName,
            listOf("P-61") to "만나지 않는 짝이라 확인할 것이 없다"
        ).flatMap { (cells, test) -> cells.map { it to test } }.toMap()

        @JvmStatic
        fun cells(): List<String> = ROWS.map { it.cell }.distinct()

        private operator fun Event.unaryPlus() = Step(this)

        private fun row(
            cell: String,
            situations: List<Situation>,
            vararg steps: Step,
            overlapped: Boolean = false,
            stock: Boolean = false,
            sent: List<String> = emptyList(),
            moneyReturned: Int = 0,
            end: State.() -> State = { this }
        ): Row {
            require(situations.isNotEmpty()) { "$cell: 상황이 없다" }
            return Row(cell, situations, steps.toList(), overlapped, stock, sent, moneyReturned, end)
        }

        private fun situations(
            number: Int,
            order: String,
            payments: List<String?>,
            refunds: List<List<RecordedRefund>>,
            shippings: List<String?>,
            stock: Stock = Stock.CONFIRMED
        ): List<Situation> = payments.flatMap { payment ->
            refunds.flatMap { refund -> shippings.map { Situation(number, order, payment, refund, it, stock) } }
        }

        private fun at(vararg numbers: Int) = SITUATIONS.filter { it.number in numbers }

        private fun at(numbers: IntRange) = SITUATIONS.filter { it.number in numbers }

        private fun List<Situation>.paid(vararg payments: String?) = filter { it.payment in payments }

        private fun List<Situation>.shipping(vararg statuses: String?) = filter { it.shipping in statuses }

        private fun List<Situation>.shipped() = filter { it.shipping != null }

        private fun List<Situation>.notPreparing() = filter { it.shipping != "PREPARING" }

        private fun List<Situation>.notMoving() = filter { it.shipping != "IN_TRANSIT" }

        private fun List<Situation>.refunded(vararg refunds: RecordedRefund) = filter { it.refunds == refunds.toList() }

        private fun List<Situation>.waiting() = filter { RecordedRefund.WAITING in it.refunds }

        private fun List<Situation>.withWaiting() = map { it.copy(refunds = listOf(RecordedRefund.WAITING)) }

        private fun List<Situation>.stock(stock: Stock) = map { it.copy(stock = stock) }
    }
}
