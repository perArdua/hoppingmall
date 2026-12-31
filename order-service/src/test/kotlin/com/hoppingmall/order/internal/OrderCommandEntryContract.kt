package com.hoppingmall.order.internal

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.sql.SQLIntegrityConstraintViolationException
import java.util.Optional

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class OrderCommandEntryContract {

    private var stored: Order? = null
    private var committedBeforeLock: () -> Unit = {}
    private val refunds = mutableListOf<Refund>()

    protected val orderRepository: OrderRepository = mock {
        on { lockById(any()) } doAnswer {
            committedBeforeLock()
            stored?.id
        }
        on { findById(any()) } doAnswer { call -> Optional.ofNullable(stored?.takeIf { it.id == call.arguments[0] }) }
        on { save(any<Order>()) } doAnswer { it.arguments[0] as Order }
    }

    protected val refundRepository: RefundRepository = mock {
        on { existsByOrderIdAndStatusAndIsFullRefundTrueAndDeletedAtIsNull(any(), any()) } doAnswer { call ->
            refunds.any {
                it.orderId == call.arguments[0] && it.status == call.arguments[1] && it.isFullRefund && it.deletedAt == null
            }
        }
    }

    protected abstract val caller: OrderCommandCaller

    enum class RefundOnRecord(val refund: () -> Refund?) {
        ABSENT({ null }),
        PARTIAL_ONLY({ refund(full = false, completed = true) }),
        FULL_NOT_COMPLETED({ refund(full = true, completed = false) }),
        FULL_SOFT_DELETED({ refund(full = true, completed = true).apply { softDelete() } })
    }

    enum class Interruption(val answer: CallerAnswer, val exception: () -> RuntimeException) {
        INVALID_STATE(CallerAnswer.Refused("C002"), { IllegalStateException("상태 오류") }),
        DUPLICATE_RESOURCE(
            CallerAnswer.Refused("C003"),
            { DataIntegrityViolationException("중복", SQLIntegrityConstraintViolationException("중복", "23000", 1062)) }
        ),
        LOCK_NOT_ACQUIRED(CallerAnswer.Failed, { CannotAcquireLockException("잠금 대기 시간 초과") }),
        UNEXPECTED(CallerAnswer.Failed, { RuntimeException("고장") })
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["PAID", "SHIPPED", "DELIVERED"])
    fun 완료된_전체_환불이_있는_주문은_REFUNDED로_닫고_준비_중인_배송도_취소한다(status: OrderStatus) {
        val order = given(status, refund(full = true, completed = true))

        assertThat(caller.close(ORDER_ID)).isEqualTo(CallerAnswer.Closed)

        assertThat(order.status).isEqualTo(OrderStatus.REFUNDED)
        assertWrittenOnce(order)
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["CREATED", "PAYING", "CANCEL_REQUESTED"])
    fun 결제가_끝나기_전이거나_취소를_요청한_주문은_환불을_보지_않고_CANCELLED로_닫고_준비_중인_배송도_취소한다(status: OrderStatus) {
        val order = given(status)

        assertThat(caller.close(ORDER_ID)).isEqualTo(CallerAnswer.Closed)

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verifyNoInteractions(refundRepository)
        assertWrittenOnce(order)
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus::class, names = ["CANCELLED", "REFUNDED"])
    fun 이미_닫힌_주문도_닫혔다고_답하고_아무것도_쓰지_않는다(status: OrderStatus) {
        val order = given(status)

        assertThat(caller.close(ORDER_ID)).isEqualTo(CallerAnswer.Closed)

        assertThat(order.status).isEqualTo(status)
        assertNothingWritten()
    }

    @Test
    fun 두_번_부르면_두_번_다_닫혔다고_답하고_한_번만_쓴다() {
        val order = given(OrderStatus.PAID, refund(full = true, completed = true))

        assertThat(List(2) { caller.close(ORDER_ID) }).containsOnly(CallerAnswer.Closed)

        assertThat(order.status).isEqualTo(OrderStatus.REFUNDED)
        assertWrittenOnce(order)
    }

    @ParameterizedTest
    @EnumSource(RefundOnRecord::class)
    fun 완료된_전체_환불이_없는_결제된_주문은_RFD014로_거절하고_그대로_둔다(onRecord: RefundOnRecord) {
        listOf(OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED).forEach { status ->
            val order = given(status, onRecord.refund())

            assertThat(caller.close(ORDER_ID)).isEqualTo(CallerAnswer.Refused("RFD014"))

            assertThat(order.status).isEqualTo(status)
        }
        assertNothingWritten()
    }

    @ParameterizedTest
    @EnumSource(
        value = OrderStatus::class,
        mode = EnumSource.Mode.EXCLUDE,
        names = ["CREATED", "PAYING", "CANCEL_REQUESTED", "PAID", "SHIPPED", "DELIVERED", "CANCELLED", "REFUNDED"]
    )
    fun 나머지_상태의_주문은_완료된_전체_환불이_있어도_ORD003으로_거절하고_그대로_둔다(status: OrderStatus) {
        val order = given(status, refund(full = true, completed = true))

        assertThat(caller.close(ORDER_ID)).isEqualTo(CallerAnswer.Refused("ORD003"))

        assertThat(order.status).isEqualTo(status)
        assertNothingWritten()
    }

    @Test
    fun 모르는_주문은_주문_없음으로_답하고_아무것도_쓰지_않는다() {
        given(OrderStatus.PAID, refund(full = true, completed = true))

        assertThat(caller.close(ORDER_ID + 1)).isEqualTo(CallerAnswer.NoOrder)

        assertNothingWritten()
    }

    @ParameterizedTest
    @CsvSource("PAYING, PAID, RFD014", "CANCEL_REQUESTED, CANCEL_FAILED, ORD003")
    fun 잠금을_얻는_동안_바뀐_주문은_잠근_뒤에_읽은_상태로_답한다(before: OrderStatus, locked: OrderStatus, code: String) {
        given(before)
        committedBeforeLock = { given(locked) }

        assertThat(caller.close(ORDER_ID)).isEqualTo(CallerAnswer.Refused(code))

        inOrder(orderRepository) {
            verify(orderRepository).lockById(ORDER_ID)
            verify(orderRepository).findById(ORDER_ID)
        }
        assertNothingWritten()
    }

    @ParameterizedTest
    @EnumSource(Interruption::class)
    fun 닫는_도중의_실패는_닫힘이나_주문_없음으로_읽히지_않는다(interruption: Interruption) {
        given(OrderStatus.PAID, refund(full = true, completed = true))
        whenever(orderRepository.cancelPreparingShipping(ORDER_ID)).thenAnswer { throw interruption.exception() }

        assertThat(caller.close(ORDER_ID)).isEqualTo(interruption.answer)
    }

    @Test
    fun 내부_토큰이_없으면_거절하고_주문을_잠그지도_읽지도_않는다() {
        given(OrderStatus.PAID, refund(full = true, completed = true))

        assertThat(caller.close(ORDER_ID, trusted = false)).isEqualTo(CallerAnswer.NotTrusted)

        verifyNoInteractions(orderRepository, refundRepository)
    }

    protected fun given(status: OrderStatus, refund: Refund? = null): Order {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("30000"))
        ReflectionTestUtils.setField(order, "id", ORDER_ID)
        order.status = status
        stored = order
        refunds.clear()
        refund?.let { refunds.add(it) }
        return order
    }

    private fun assertWrittenOnce(order: Order) {
        verify(orderRepository, times(1)).save(any<Order>())
        verify(orderRepository, times(1)).cancelPreparingShipping(any())
        inOrder(orderRepository) {
            verify(orderRepository).lockById(ORDER_ID)
            verify(orderRepository).save(order)
            verify(orderRepository).cancelPreparingShipping(ORDER_ID)
        }
    }

    private fun assertNothingWritten() {
        verify(orderRepository, never()).save(any<Order>())
        verify(orderRepository, never()).cancelPreparingShipping(any())
    }

    companion object {
        const val ORDER_ID = 7001L
        private const val BUYER_ID = 31L

        fun refund(full: Boolean, completed: Boolean, orderId: Long = ORDER_ID): Refund = Refund.create(
            orderId = orderId, paymentId = 900L, buyerId = BUYER_ID, sellerId = 5L,
            reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
            refundAmount = BigDecimal(if (full) "30000" else "10000"), isFullRefund = full
        ).apply {
            if (completed) {
                approve(BUYER_ID)
                complete()
            }
        }
    }
}
