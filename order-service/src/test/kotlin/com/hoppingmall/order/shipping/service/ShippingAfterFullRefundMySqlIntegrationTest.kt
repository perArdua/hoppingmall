package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.internal.InternalOrderCloseService
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.dto.request.RefundApprovalRequest
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundNotCompletedException
import com.hoppingmall.order.refund.service.RefundCommandServiceImpl
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingCreateRequest
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import com.hoppingmall.order.support.confirmedStockWindow
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.AutowireCapableBeanFactory
import org.springframework.http.HttpStatus
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.springframework.transaction.PlatformTransactionManager

@DisplayName("전체 환불이 끝났지만 아직 닫히지 않은 주문의 배송 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ShippingAfterFullRefundMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    enum class Entry(val shippingBefore: ShippingStatus?) {
        CREATE(null),
        CREATE_AS_ADMIN(null),
        RECREATE(ShippingStatus.FAILED),
        START_BY_ID(ShippingStatus.PREPARING),
        START_BY_ID_AS_ADMIN(ShippingStatus.PREPARING),
        START_BY_ORDER(ShippingStatus.PREPARING),
        START_BY_ORDER_AS_ADMIN(ShippingStatus.PREPARING)
    }

    @Autowired
    private lateinit var beanFactory: AutowireCapableBeanFactory

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var internalOrderCloseService: InternalOrderCloseService

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var refundItemRepository: RefundItemRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private lateinit var shippingCommandService: ShippingCommandServiceImpl

    @BeforeEach
    fun setUp() {
        listOf("refund_items", "refunds", "shippings").forEach { jdbcTemplate.update("DELETE FROM $it") }
        shippingCommandService = beanFactory.initializeBean(
            ShippingCommandServiceImpl(
                shippingRepository, orderRepository, orderItemRepository, refundRepository, transactionalEventPublisher, ObjectMapper(),
                paymentQueryPort, confirmedStockWindow(), transactionManager
            ),
            "shippingCommandService"
        ) as ShippingCommandServiceImpl
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 전체_환불이_끝난_주문은_닫히기_전에도_배송할_수_없다(entry: Entry) {
        val order = savePaidOrder(entry)

        completeRefund(order, 0 to 2, 1 to 1)

        assertRefused(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 나누어_한_환불이_모두_끝나_전체가_환불된_주문은_배송할_수_없다(entry: Entry) {
        val order = savePaidOrder(entry)

        completeRefund(order, 0 to 1)
        completeRefund(order, 0 to 1, 1 to 1)

        assertRefused(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 두_판매자의_상품이_따로_모두_환불된_주문은_배송할_수_없다(entry: Entry) {
        val order = savePaidOrder(entry, secondSellerId = OTHER_SELLER_ID)

        completeRefund(order, 0 to 2)
        completeRefund(order, 1 to 1)

        assertRefused(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 판매자가_전체_환불을_승인한_주문은_배송할_수_없다(entry: Entry) {
        val order = savePaidOrder(entry)
        val requested = refund(order, 0 to 2, 1 to 1, reason = RefundReason.DEFECTIVE)
        assertThat(requested.status).isEqualTo(RefundStatus.REQUESTED)

        refundCommandService.approveRefund(requested.id, SELLER_ID)

        assertRefused(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 나누어_요청한_환불을_늦게_요청한_것부터_승인해도_전체가_환불되면_배송할_수_없다(entry: Entry) {
        val order = savePaidOrder(entry)
        val first = refund(order, 0 to 2, reason = RefundReason.DEFECTIVE)
        val second = refund(order, 1 to 1, reason = RefundReason.DEFECTIVE)

        refundCommandService.approveRefund(second.id, SELLER_ID)
        refundCommandService.approveRefund(first.id, SELLER_ID)

        assertRefused(entry, order)
    }

    @Test
    fun 배송_중에_전체_환불되고_배송에_실패한_주문은_배송을_다시_등록할_수_없다() {
        val order = savePaidOrder(Entry.START_BY_ID)
        ship(Entry.START_BY_ID, order)
        val requested = refund(order, 0 to 2, 1 to 1, reason = RefundReason.DEFECTIVE)
        refundCommandService.approveRefund(requested.id, SELLER_ID)

        move(order, ShippingStatus.FAILED)

        assertThat(orderStatus(order)).isEqualTo("PAID")
        assertThat(shippingStatus(order)).isEqualTo("FAILED")
        assertRefused(Entry.RECREATE, order, shippingAfter = "FAILED")
    }

    @Test
    fun 이미_떠난_배송은_전체_환불이_끝나도_배송_완료로_바꿀_수_있다() {
        val order = savePaidOrder(Entry.START_BY_ID)
        ship(Entry.START_BY_ID, order)
        val requested = refund(order, 0 to 2, 1 to 1, reason = RefundReason.DEFECTIVE)
        refundCommandService.approveRefund(requested.id, SELLER_ID)

        move(order, ShippingStatus.DELIVERED)

        assertThat(orderStatus(order)).isEqualTo("DELIVERED")
        assertThat(shippingStatus(order)).isEqualTo("DELIVERED")
    }

    @Test
    fun 배송_중에_환불로_닫힌_주문이_도착하면_도착한_기간에_판매와_환불을_함께_정산해_판매자에게_반품_배송비가_남는다() {
        val order = savePaidOrder(Entry.START_BY_ID)
        ship(Entry.START_BY_ID, order)
        val refund = completeRefund(order, 0 to 2, 1 to 1)
        internalOrderCloseService.close(order.id)
        val closedAt = LocalDateTime.now().minusDays(40)
        jdbcTemplate.update("UPDATE refunds SET completed_at = ? WHERE id = ?", closedAt, refund.id)
        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?", closedAt, order.id)
        jdbcTemplate.update("UPDATE shippings SET updated_at = ? WHERE order_id = ?", closedAt, order.id)
        val deliveredFrom = LocalDateTime.now().minusDays(1)
        val deliveredTo = LocalDateTime.now().plusDays(1)
        assertThat(settled(closedAt.minusDays(1), deliveredTo)).isEqualTo(BigDecimal.ZERO to BigDecimal.ZERO)

        move(order, ShippingStatus.DELIVERED)

        assertThat(settled(deliveredFrom, deliveredTo)).isEqualTo(BigDecimal("30000.00") to BigDecimal("27000.00"))
        assertThat(settled(closedAt.minusDays(1), deliveredFrom)).isEqualTo(BigDecimal.ZERO to BigDecimal.ZERO)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 일부만_환불된_주문은_배송한다(entry: Entry) {
        val order = savePaidOrder(entry)

        completeRefund(order, 0 to 1)

        assertShipped(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 전체_환불이_판매자_확인을_기다리는_주문은_배송한다(entry: Entry) {
        val order = savePaidOrder(entry)

        assertThat(refund(order, 0 to 2, 1 to 1, reason = RefundReason.DEFECTIVE).status)
            .isEqualTo(RefundStatus.REQUESTED)

        assertShipped(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 전체_환불이_거절된_주문은_배송한다(entry: Entry) {
        val order = savePaidOrder(entry)
        val requested = refund(order, 0 to 2, 1 to 1, reason = RefundReason.DEFECTIVE)

        refundCommandService.rejectRefund(requested.id, SELLER_ID, RefundApprovalRequest(rejectionReason = "하자가 아님"))

        assertShipped(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 먼저_낸_환불이_확인을_기다리면_나머지가_모두_환불돼도_주문을_닫지_않고_배송한다(entry: Entry) {
        val order = savePaidOrder(entry, secondSellerId = OTHER_SELLER_ID)
        assertThat(refund(order, 0 to 2, reason = RefundReason.DEFECTIVE).status).isEqualTo(RefundStatus.REQUESTED)
        assertThat(completeRefund(order, 1 to 1).isFullRefund).isFalse()

        assertThatThrownBy { internalOrderCloseService.close(order.id) }.isInstanceOf(RefundNotCompletedException::class.java)
        assertShipped(entry, order)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 전체_환불이_먼저_주문을_잠그면_기다리던_배송은_환불을_보고_거절된다(entry: Entry) {
        val order = savePaidOrder(entry)
        val refunding = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            refunding.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }.whenever(refundEventPublisher).publishRefundCompletedEvent(any())

        val refund = executor.submit<RefundResponse> { completeRefund(order, 0 to 2, 1 to 1) }
        assertThat(refunding.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        val enteredAt = AtomicLong()
        val shipment = executor.submit {
            enteredAt.set(System.currentTimeMillis())
            ship(entry, order)
        }
        try {
            awaitLockWait(shipment, enteredAt, "배송", "orders")
        } finally {
            release.countDown()
        }

        refund.get(WAIT_SECONDS, TimeUnit.SECONDS)
        val failure = catchThrowable { shipment.get(WAIT_SECONDS, TimeUnit.SECONDS) }
        assertThat(failure).isInstanceOf(ExecutionException::class.java)
        assertFullyRefunded(failure.cause)
        assertNotShipped(order, entry.shippingBefore?.name)
    }

    @Test
    fun 배송_시작이_먼저_주문을_잠그면_기다리던_전체_환불은_끝나지_않고_판매자_확인을_기다린다() {
        val order = savePaidOrder(Entry.START_BY_ID)
        val shipping = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            shipping.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }.whenever(transactionalEventPublisher).publishEvent(any(), any(), any(), any(), any(), any())

        val shipment = executor.submit { ship(Entry.START_BY_ID, order) }
        assertThat(shipping.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        val enteredAt = AtomicLong()
        val refund = executor.submit<RefundResponse> {
            enteredAt.set(System.currentTimeMillis())
            refund(order, 0 to 2, 1 to 1)
        }
        try {
            awaitLockWait(refund, enteredAt, "환불", "orders")
        } finally {
            release.countDown()
        }

        shipment.get(WAIT_SECONDS, TimeUnit.SECONDS)
        assertThat(refund.get(WAIT_SECONDS, TimeUnit.SECONDS).status).isEqualTo(RefundStatus.REQUESTED)
        assertThat(orderStatus(order)).isEqualTo("SHIPPED")
        assertThat(shippingStatus(order)).isEqualTo("IN_TRANSIT")
    }

    private fun assertRefused(entry: Entry, order: SavedOrder, shippingAfter: String? = entry.shippingBefore?.name) {
        assertFullyRefunded(catchThrowable { ship(entry, order) })
        assertNotShipped(order, shippingAfter)
    }

    private fun assertFullyRefunded(failure: Throwable?) {
        assertThat(failure).isInstanceOfSatisfying(BusinessException::class.java) {
            assertThat(it.errorCode.code).isEqualTo("SHP007")
            assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            assertThat(it.errorCode.message).isEqualTo("환불이 끝나 보낼 상품이 남아 있지 않아 배송할 수 없습니다.")
        }
    }

    private fun assertNotShipped(order: SavedOrder, shippingAfter: String?) {
        assertThat(orderStatus(order)).isEqualTo("PAID")
        assertThat(shippingStatus(order)).isEqualTo(shippingAfter)
    }

    private fun assertShipped(entry: Entry, order: SavedOrder) {
        ship(entry, order)

        val started = entry.shippingBefore == ShippingStatus.PREPARING
        assertThat(orderStatus(order)).isEqualTo(if (started) "SHIPPED" else "PAID")
        assertThat(shippingStatus(order)).isEqualTo(if (started) "IN_TRANSIT" else "PREPARING")
    }

    private fun settled(from: LocalDateTime, to: LocalDateTime): Pair<BigDecimal, BigDecimal> {
        val sales = orderItemRepository.findDeliveredItemsBySellerAndPeriod(SELLER_ID, from, to).map { it.totalPrice }
        val refunds = refundItemRepository.findSettlementRefundsBySellerAndPeriod(SELLER_ID, from, to).map { it.saleAmount }
        return sales.fold(BigDecimal.ZERO, BigDecimal::add) to refunds.fold(BigDecimal.ZERO, BigDecimal::add)
    }

    private fun ship(entry: Entry, order: SavedOrder) {
        when (entry) {
            Entry.CREATE, Entry.RECREATE -> create(order, SELLER_ID, isAdmin = false)
            Entry.CREATE_AS_ADMIN -> create(order, ADMIN_ID, isAdmin = true)
            Entry.START_BY_ID -> move(order, ShippingStatus.IN_TRANSIT)
            Entry.START_BY_ID_AS_ADMIN -> move(order, ShippingStatus.IN_TRANSIT, ADMIN_ID, isAdmin = true)
            Entry.START_BY_ORDER -> shippingCommandService.updateStatusByOrderAsSeller(SELLER_ID, order.id, OrderStatus.SHIPPED)
            Entry.START_BY_ORDER_AS_ADMIN ->
                shippingCommandService.updateStatusByOrder(ADMIN_ID, order.id, OrderStatus.SHIPPED, true)
        }
    }

    private fun create(order: SavedOrder, userId: Long, isAdmin: Boolean) {
        shippingCommandService.createShipping(
            userId,
            ShippingCreateRequest(
                orderId = order.id, carrierName = "한진택배", trackingNumber = "NEW-${order.id}",
                recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울",
                sellerId = SELLER_ID.takeIf { isAdmin }
            ),
            isAdmin
        )
    }

    private fun move(order: SavedOrder, status: ShippingStatus, userId: Long = SELLER_ID, isAdmin: Boolean = false) {
        val shippingId = jdbcTemplate.queryForObject("SELECT id FROM shippings WHERE order_id = ?", Long::class.java, order.id)!!
        shippingCommandService.updateShippingStatus(userId, shippingId, ShippingStatusUpdateRequest(status), isAdmin)
    }

    private fun completeRefund(order: SavedOrder, vararg quantities: Pair<Int, Int>): RefundResponse {
        val requested = refund(order, *quantities)
        val completed =
            if (requested.status == RefundStatus.REQUESTED) refundCommandService.approveRefund(requested.id, requested.sellerId)
            else requested
        assertThat(completed.status).isEqualTo(RefundStatus.COMPLETED)
        return completed
    }

    private fun refund(
        order: SavedOrder,
        vararg quantities: Pair<Int, Int>,
        reason: RefundReason = RefundReason.CHANGE_OF_MIND
    ): RefundResponse =
        refundCommandService.requestRefund(
            BUYER_ID,
            RefundCreateRequest(
                orderId = order.id,
                reason = reason,
                items = quantities.map { (index, quantity) -> RefundItemRequest(order.itemIds[index], quantity) }
            )
        )

    private fun savePaidOrder(entry: Entry, secondSellerId: Long = SELLER_ID): SavedOrder {
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("30000"))).id!!
        val itemIds = listOf(SELLER_ID to 2, secondSellerId to 1).mapIndexed { index, (sellerId, quantity) ->
            orderItemRepository.saveAndFlush(
                OrderItem.create(
                    orderId = orderId, sellerId = sellerId, productId = 300L + index,
                    productName = "상품$index", productPrice = BigDecimal("10000"), quantity = quantity
                )
            ).id!!
        }
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        entry.shippingBefore?.let {
            shippingRepository.saveAndFlush(
                Shipping.create(
                    orderId = orderId, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-$orderId",
                    recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울"
                )
            )
            jdbcTemplate.update("UPDATE shippings SET status = ? WHERE order_id = ?", it.name, orderId)
        }
        val payment = PaymentInfo(
            id = PAYMENT_ID, orderId = orderId, amount = BigDecimal("30000"),
            pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS"
        )
        whenever(paymentQueryPort.findByOrderId(orderId)).thenReturn(payment)
        whenever(paymentQueryPort.findById(PAYMENT_ID)).thenReturn(payment)
        whenever(paymentQueryPort.findStatusAfterRunningChange(orderId)).thenReturn(payment.status)
        return SavedOrder(orderId, itemIds)
    }

    private fun orderStatus(order: SavedOrder): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, order.id)!!

    private fun shippingStatus(order: SavedOrder): String? =
        jdbcTemplate.queryForList("SELECT status FROM shippings WHERE order_id = ?", String::class.java, order.id).singleOrNull()

    private class SavedOrder(val id: Long, val itemIds: List<Long>)

    companion object {
        private const val BUYER_ID = 41L
        private const val SELLER_ID = 5L
        private const val OTHER_SELLER_ID = 6L
        private const val ADMIN_ID = 1L
        private const val PAYMENT_ID = 904L
        private const val WAIT_SECONDS = 15L
    }
}
