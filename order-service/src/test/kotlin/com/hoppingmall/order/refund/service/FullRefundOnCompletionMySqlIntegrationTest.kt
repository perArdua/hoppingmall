package com.hoppingmall.order.refund.service

import com.hoppingmall.order.internal.InternalOrderCloseService
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.order.refund.dto.request.RefundApprovalRequest
import com.hoppingmall.order.refund.dto.request.RefundCreateRequest
import com.hoppingmall.order.refund.dto.request.RefundItemRequest
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundNotCompletedException
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("끝난 환불만으로 정하는 전체 환불 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class FullRefundOnCompletionMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var internalOrderCloseService: InternalOrderCloseService

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    private val events = CopyOnWriteArrayList<RefundCompletedEvent>()

    @BeforeEach
    fun setUp() {
        listOf("refund_items", "refunds", "shippings").forEach { jdbcTemplate.update("DELETE FROM $it") }
        doAnswer { events.add(it.getArgument(0)) }.whenever(refundEventPublisher).publishRefundCompletedEvent(any())
    }

    @Test
    fun 앞선_환불이_확인을_기다리는_동안_끝난_나머지_환불은_전체_환불이_아니고_주문도_닫히지_않는다() {
        val order = savePaidOrder(10000 to 2, 10000 to 1)
        val waiting = request(order, 0 to 2)

        val completed = refundAtOnce(order, 1 to 1)

        assertThat(completed.status).isEqualTo(RefundStatus.COMPLETED)
        assertPartial(completed)
        assertStaysOpen(order)

        reject(waiting)

        assertStaysOpen(order)
    }

    @Test
    fun 기다리던_마지막_환불을_승인하면_쿠폰과_함께_전체_환불로_끝나고_주문이_닫힌다() {
        val order = savePaidOrder(10000 to 2, 10000 to 1)
        val waiting = request(order, 0 to 2)
        val completed = refundAtOnce(order, 1 to 1)

        val last = approve(waiting)

        assertPartial(completed)
        assertFull(last)
        assertThat(completedFullRefunds(order)).containsExactly(last.id)
        assertThat(internalOrderCloseService.close(order.id)).isEqualTo(InternalOrderCloseService.OrderClosing.CLOSED)
        assertThat(orderStatus(order)).isEqualTo("REFUNDED")
    }

    @Test
    fun 앞선_환불이_거절된_뒤_승인된_환불은_전체_환불이_아니고_거절된_상품을_다시_환불하면_전체_환불이다() {
        val order = savePaidOrder(10000 to 2, 10000 to 1)
        val first = request(order, 0 to 2)
        val second = request(order, 1 to 1)
        assertThat(listOf(first, second).map { it.isFullRefund }).containsExactly(false, true)

        reject(first)
        assertPartial(approve(second))
        assertStaysOpen(order)

        val again = request(order, 0 to 2)
        assertThat(again.isFullRefund).isTrue()
        assertFull(approve(again))
        assertThat(completedFullRefunds(order)).containsExactly(again.id)
    }

    @ParameterizedTest
    @CsvSource("0, 1", "1, 0")
    fun 함께_기다리던_두_환불은_어느_순서로_승인해도_마지막에_끝난_하나만_전체_환불이다(firstApproved: Int, lastApproved: Int) {
        val order = savePaidOrder(10000 to 2, 10000 to 1)
        val requested = listOf(request(order, 0 to 2), request(order, 1 to 1))

        assertPartial(approve(requested[firstApproved]))
        assertStaysOpen(order)
        assertFull(approve(requested[lastApproved]))

        assertThat(completedFullRefunds(order)).containsExactly(requested[lastApproved].id)
    }

    @ParameterizedTest
    @ValueSource(strings = ["012", "021", "102", "120", "201", "210"])
    fun 나누어떨어지지_않는_포인트도_승인_순서와_상관없이_마지막_환불이_나머지를_가져가_쓴_포인트와_같다(approvalOrder: String) {
        val order = savePaidOrder(10000 to 1, 7000 to 1, 3000 to 1, usedPoints = 1000)
        val requested = (0..2).map { request(order, it to 1) }
        val proportional = listOf(500, 350, 150)

        val approved = approvalOrder.map { it.digitToInt() }.map { it to approve(requested[it]) }

        approved.dropLast(1).forEach { (index, refund) -> assertPoints(refund.pointRefundAmount, proportional[index]) }
        assertPoints(returnedPoints(order), 1000)
    }

    @ParameterizedTest
    @ValueSource(strings = ["012", "021", "102", "120", "201", "210"])
    fun 버려진_끝수는_마지막에_끝난_환불에만_더해진다(approvalOrder: String) {
        val order = savePaidOrder(10000 to 1, 10000 to 1, 10000 to 1, usedPoints = 1000)
        val requested = (0..2).map { request(order, it to 1) }

        val approved = approvalOrder.map { approve(requested[it.digitToInt()]) }

        assertThat(approved.map { it.pointRefundAmount.toInt() }).containsExactly(333, 333, 334)
        assertThat(events.map { it.pointRefundAmount.toInt() }).containsExactly(333, 333, 334)
        assertPoints(returnedPoints(order), 1000)
    }

    @Test
    fun 거절된_환불의_포인트는_다시_신청해_끝난_환불로_돌아가고_합은_쓴_포인트와_같다() {
        val order = savePaidOrder(10000 to 1, 10000 to 1, 10000 to 1, usedPoints = 1000)
        val first = request(order, 0 to 1)
        val second = request(order, 1 to 1)
        assertPoints(refundAtOnce(order, 2 to 1).pointRefundAmount, 333)

        reject(first)
        assertPoints(approve(second).pointRefundAmount, 333)
        assertPoints(returnedPoints(order), 666)

        assertPoints(refundAtOnce(order, 0 to 1).pointRefundAmount, 334)
        assertPoints(returnedPoints(order), 1000)
    }

    @Test
    fun 같은_상품을_수량으로_나눠_환불해도_수량이_모두_끝나야_전체_환불이다() {
        val order = savePaidOrder(10000 to 3, 5000 to 1, usedPoints = 1000)
        val other = request(order, 1 to 1)

        assertPartial(refundAtOnce(order, 0 to 2))
        assertPartial(refundAtOnce(order, 0 to 1))
        assertStaysOpen(order)
        assertFull(approve(other))

        assertPoints(returnedPoints(order), 1000)
    }

    @Test
    fun 수량_셋_중_둘을_환불하고_나머지_하나를_환불하면_나중_환불만_전체_환불이다() {
        val order = savePaidOrder(10000 to 3)

        assertPartial(refundAtOnce(order, 0 to 2))
        assertFull(refundAtOnce(order, 0 to 1))
    }

    @ParameterizedTest
    @CsvSource("0, 1", "1, 0")
    fun 두_승인이_동시에_들어와도_나중에_끝난_하나만_전체_환불이다(firstApproved: Int, lastApproved: Int) {
        val order = savePaidOrder(10000 to 2, 10000 to 1, usedPoints = 1000)
        val requested = listOf(request(order, 0 to 2), request(order, 1 to 1))
        val approving = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            events.add(it.getArgument(0))
            approving.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }.whenever(refundEventPublisher).publishRefundCompletedEvent(any())

        val first = executor.submit<RefundResponse> { approve(requested[firstApproved]) }
        assertThat(approving.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        val enteredAt = AtomicLong()
        val last = executor.submit<RefundResponse> {
            enteredAt.set(System.currentTimeMillis())
            approve(requested[lastApproved])
        }
        try {
            awaitLockWait(last, enteredAt, "두 번째 승인", "orders")
        } finally {
            release.countDown()
        }

        assertPartial(first.get(WAIT_SECONDS, TimeUnit.SECONDS))
        assertFull(last.get(WAIT_SECONDS, TimeUnit.SECONDS))
        assertThat(completedFullRefunds(order)).containsExactly(requested[lastApproved].id)
        assertPoints(returnedPoints(order), 1000)
    }

    @Test
    fun 이전_기준으로_이미_전체_환불이_끝난_주문의_남은_환불은_전체_환불_이벤트를_또_내지_않고_저장된_포인트를_돌려준다() {
        val order = savePaidOrder(10000 to 2, 10000 to 1, usedPoints = 1000)
        val waiting = request(order, 0 to 2)
        val completed = refundAtOnce(order, 1 to 1)
        recordedBefore(completed, isFullRefund = true, points = 334)
        internalOrderCloseService.close(order.id)
        events.clear()

        val last = approve(waiting)

        assertPartial(last)
        assertPoints(last.pointRefundAmount, 666)
        assertThat(completedFullRefunds(order)).containsExactly(completed.id)
        assertPoints(returnedPoints(order), 1000)
    }

    @Test
    fun 이전_기준으로_전체_환불이_끝난_주문에_전체_환불로_적힌_채_기다리던_환불은_일부_환불로_끝나고_저장된_포인트를_돌려준다() {
        val order = savePaidOrder(10000 to 2, 10000 to 1, usedPoints = 1000)
        val rejected = request(order, 0 to 2)
        val waiting = request(order, 1 to 1)
        reject(rejected)
        val again = request(order, 0 to 2)
        completedBefore(again)
        assertThat(listOf(recorded(again), recorded(waiting))).containsExactly(true to 666, true to 334)

        assertPartial(approve(waiting))

        assertThat(recorded(waiting)).isEqualTo(false to 334)
        assertThat(completedFullRefunds(order)).containsExactly(again.id)
        assertPoints(returnedPoints(order), 1000)
    }

    @Test
    fun 포인트_몫을_기록하기_전에_끝난_전체_환불이_있으면_남은_환불이_쓴_포인트를_또_돌려주지_않는다() {
        val order = savePaidOrder(10000 to 2, 10000 to 1, usedPoints = 1000)
        val waiting = request(order, 0 to 2)
        val completed = refundAtOnce(order, 1 to 1)
        recordedBefore(waiting, isFullRefund = false, points = 0)
        recordedBefore(completed, isFullRefund = true, points = 0)

        val last = approve(waiting)

        assertPartial(last)
        assertPoints(last.pointRefundAmount, 0)
    }

    @Test
    fun 신청할_때_적은_값은_먼저_끝나면_일부_환불로_마지막에_끝나면_전체_환불로_바로잡힌다() {
        val order = savePaidOrder(10000 to 1, 10000 to 1, 10000 to 1, usedPoints = 1000)
        val first = request(order, 0 to 1)
        val second = request(order, 1 to 1, 2 to 1)
        assertThat(listOf(recorded(first), recorded(second))).containsExactly(false to 333, true to 667)

        assertPartial(approve(second))
        assertThat(listOf(recorded(first), recorded(second))).containsExactly(false to 333, false to 666)

        assertFull(approve(first))
        assertThat(listOf(recorded(first), recorded(second))).containsExactly(true to 334, false to 666)
    }

    @Test
    fun 끝날_때의_포인트는_아직_기다리는_환불에_적힌_몫을_빼지_않고_정한다() {
        val order = savePaidOrder(10000 to 1, 10000 to 1, 10000 to 1, usedPoints = 500)
        val rejected = listOf(request(order, 0 to 1), request(order, 1 to 1))
        val waiting = request(order, 2 to 1)
        assertThat(recorded(waiting)).isEqualTo(true to 168)
        rejected.forEach { reject(it) }
        val again = request(order, 0 to 1, 1 to 1)
        assertThat(recorded(again)).isEqualTo(true to 332)

        assertPartial(approve(again))
        assertFull(approve(waiting))

        assertThat(listOf(recorded(again), recorded(waiting))).containsExactly(false to 333, true to 167)
    }

    @Test
    fun 바로_끝나는_환불도_기다리는_환불을_빼고_다시_계산한_값으로_끝난다() {
        val order = savePaidOrder(10000 to 1, 10000 to 1, 10000 to 1, usedPoints = 1000)
        val waiting = request(order, 0 to 1)

        val completed = refundAtOnce(order, 1 to 1, 2 to 1)

        assertPartial(completed)
        assertThat(recorded(completed)).isEqualTo(false to 666)
        assertFull(approve(waiting))
        assertThat(recorded(waiting)).isEqualTo(true to 334)
    }

    @Test
    fun 전체_환불로_적힌_채_기다리던_환불은_나머지가_거절되면_일부_환불로_바로잡힌다() {
        val order = savePaidOrder(10000 to 1, 10000 to 1, 10000 to 1, usedPoints = 1000)
        val first = request(order, 0 to 1)
        val second = request(order, 1 to 1, 2 to 1)
        assertThat(recorded(second)).isEqualTo(true to 667)
        reject(first)

        val completed = approve(second)

        assertPartial(completed)
        assertPoints(completed.pointRefundAmount, 666)
        assertThat(completedFullRefunds(order)).isEmpty()
        assertStaysOpen(order)
    }

    private fun assertPartial(refund: RefundResponse) = assertCompleted(refund, isFullRefund = false, couponId = null)

    private fun assertFull(refund: RefundResponse) = assertCompleted(refund, isFullRefund = true, couponId = COUPON_ID)

    private fun assertCompleted(refund: RefundResponse, isFullRefund: Boolean, couponId: Long?) {
        assertThat(refund.status).isEqualTo(RefundStatus.COMPLETED)
        assertThat(refund.isFullRefund).isEqualTo(isFullRefund)
        val event = events.single { it.refundId == refund.id }
        assertThat(event.isFullRefund).isEqualTo(isFullRefund)
        assertThat(event.couponId).isEqualTo(couponId)
        assertThat(event.pointRefundAmount).isEqualByComparingTo(refund.pointRefundAmount)
    }

    private fun assertStaysOpen(order: SavedOrder) {
        assertThatThrownBy { internalOrderCloseService.close(order.id) }.isInstanceOf(RefundNotCompletedException::class.java)
        assertThat(orderStatus(order)).isEqualTo("PAID")
    }

    private fun assertPoints(actual: BigDecimal, expected: Int) {
        assertThat(actual).isEqualByComparingTo(BigDecimal(expected))
    }

    private fun request(order: SavedOrder, vararg quantities: Pair<Int, Int>): RefundResponse =
        refund(order, RefundReason.DEFECTIVE, *quantities).also { assertThat(it.status).isEqualTo(RefundStatus.REQUESTED) }

    private fun refundAtOnce(order: SavedOrder, vararg quantities: Pair<Int, Int>): RefundResponse =
        refund(order, RefundReason.CHANGE_OF_MIND, *quantities)

    private fun refund(order: SavedOrder, reason: RefundReason, vararg quantities: Pair<Int, Int>): RefundResponse =
        refundCommandService.requestRefund(
            BUYER_ID,
            RefundCreateRequest(
                orderId = order.id,
                reason = reason,
                items = quantities.map { (index, quantity) -> RefundItemRequest(order.itemIds[index], quantity) }
            )
        )

    private fun approve(refund: RefundResponse): RefundResponse = refundCommandService.approveRefund(refund.id, SELLER_ID)

    private fun reject(refund: RefundResponse) {
        refundCommandService.rejectRefund(refund.id, SELLER_ID, RefundApprovalRequest(rejectionReason = "하자가 아님"))
    }

    private fun recordedBefore(refund: RefundResponse, isFullRefund: Boolean, points: Int) {
        jdbcTemplate.update(
            "UPDATE refunds SET is_full_refund = ?, point_refund_amount = ? WHERE id = ?", isFullRefund, points, refund.id
        )
    }

    private fun recorded(refund: RefundResponse): Pair<Boolean, Int> =
        jdbcTemplate.queryForObject(
            "SELECT is_full_refund, point_refund_amount FROM refunds WHERE id = ?",
            { row, _ -> row.getBoolean(1) to row.getBigDecimal(2).intValueExact() },
            refund.id
        )!!

    private fun completedBefore(refund: RefundResponse) {
        jdbcTemplate.update("UPDATE refunds SET status = 'COMPLETED', completed_at = NOW(6) WHERE id = ?", refund.id)
    }

    private fun savePaidOrder(vararg lines: Pair<Int, Int>, usedPoints: Int = 0): SavedOrder {
        val totalAmount = BigDecimal(lines.sumOf { (price, quantity) -> price * quantity })
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = totalAmount)).id!!
        val itemIds = lines.mapIndexed { index, (price, quantity) ->
            orderItemRepository.saveAndFlush(
                OrderItem.create(
                    orderId = orderId, sellerId = SELLER_ID, productId = 400L + index,
                    productName = "상품$index", productPrice = BigDecimal(price), quantity = quantity
                )
            ).id!!
        }
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        val payment = PaymentInfo(
            id = PAYMENT_ID, orderId = orderId, amount = totalAmount.subtract(BigDecimal(usedPoints)),
            pointAmount = BigDecimal(usedPoints), couponId = COUPON_ID, status = "SUCCESS"
        )
        whenever(paymentQueryPort.findByOrderId(orderId)).thenReturn(payment)
        whenever(paymentQueryPort.findById(PAYMENT_ID)).thenReturn(payment)
        return SavedOrder(orderId, itemIds)
    }

    private fun completedFullRefunds(order: SavedOrder): List<Long> =
        jdbcTemplate.queryForList(
            "SELECT id FROM refunds WHERE order_id = ? AND status = 'COMPLETED' AND is_full_refund = 1", Long::class.java, order.id
        )

    private fun returnedPoints(order: SavedOrder): BigDecimal =
        jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(point_refund_amount), 0) FROM refunds WHERE order_id = ? AND status = 'COMPLETED'",
            BigDecimal::class.java,
            order.id
        )!!

    private fun orderStatus(order: SavedOrder): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, order.id)!!

    private class SavedOrder(val id: Long, val itemIds: List<Long>)

    companion object {
        private const val BUYER_ID = 41L
        private const val SELLER_ID = 5L
        private const val PAYMENT_ID = 905L
        private const val COUPON_ID = 77L
        private const val WAIT_SECONDS = 15L
    }
}
