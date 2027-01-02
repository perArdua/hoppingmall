package com.hoppingmall.order.internal

import com.hoppingmall.order.grpc.GrpcOrderQueryService
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.SellerPeriodRequest
import com.hoppingmall.order.grpc.TerminalCheckRequest
import com.hoppingmall.order.grpc.completedRefundListResponse
import com.hoppingmall.order.grpc.completedRefundResponse
import com.hoppingmall.order.grpc.orderItemListResponse
import com.hoppingmall.order.grpc.orderItemResponse
import com.hoppingmall.order.grpc.orderSummaryResponse
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.SettlementRefundProjection
import com.hoppingmall.order.support.advanceTo
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional
import java.util.TimeZone

@DisplayName("주문·정산용 내부 조회 gRPC가 답하는 값")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InternalOrderGrpcQueryTest {

    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val refundItemRepository: RefundItemRepository = mock()
    private val queryService = InternalOrderQueryService(orderRepository, orderItemRepository, refundItemRepository)
    private val grpc = GrpcOrderQueryService(orderRepository, orderItemRepository, mock(), queryService)

    @Test
    fun 주문_요약의_총액은_소수_둘째_자리까지_반올림하고_상태는_enum_이름이다() {
        listOf(
            Triple("15000", OrderStatus.PAYING, "15000.00"),
            Triple("12345.5", OrderStatus.CREATED, "12345.50"),
            Triple("100.005", OrderStatus.PAID, "100.01")
        ).forEach { (stored, orderStatus, expected) ->
            whenever(orderRepository.findById(42L)).thenReturn(Optional.of(order(42L, orderStatus, BigDecimal(stored))))

            assertThat(runBlocking { grpc.getOrderSummary(orderIdRequest(42L)) }).isEqualTo(
                orderSummaryResponse {
                    orderId = 42L
                    buyerId = BUYER_ID
                    totalAmount = expected
                    status = orderStatus.name
                }
            )
        }
    }

    @Test
    fun 없는_주문은_NOT_FOUND다() {
        whenever(orderRepository.findById(99L)).thenReturn(Optional.empty())

        assertThatThrownBy { runBlocking { grpc.getOrderSummary(orderIdRequest(99L)) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
            }
    }

    @Test
    fun 끝난_예약은_중복_없이_정렬해_주고_취소된_예약을_따로_준다() {
        val items = listOf(
            item(11L, 3L, "rsv-refunded"), item(12L, 1L, "rsv-cancelled"), item(13L, 2L, "rsv-paid"),
            item(14L, 1L, "rsv-shared"), item(15L, 2L, "rsv-shared"), item(16L, 98L, "rsv-orphan"),
            item(17L, 3L, "rsv-ended"), item(18L, 1L, "rsv-ended")
        )
        val orders = listOf(
            order(1L, OrderStatus.CANCELLED), order(2L, OrderStatus.PAID), order(3L, OrderStatus.REFUNDED)
        )
        whenever(orderItemRepository.findByReservationIdIn(any())).thenReturn(items)
        whenever(orderRepository.findAllById(any())).thenReturn(orders)
        val asked = listOf(
            "rsv-refunded", "rsv-unknown", "rsv-shared", "rsv-paid", "rsv-orphan", "rsv-ended", "rsv-cancelled",
            "rsv-refunded"
        )

        val overGrpc = terminalCheck(asked)

        assertThat(overGrpc.terminalReservationIdsList).containsExactly("rsv-cancelled", "rsv-ended", "rsv-refunded")
        assertThat(overGrpc.cancelledReservationIdsList).containsExactly("rsv-cancelled", "rsv-ended")
        val queried = argumentCaptor<Collection<String>>()
        verify(orderItemRepository).findByReservationIdIn(queried.capture())
        assertThat(queried.firstValue).containsExactlyElementsOf(asked.distinct())
    }

    @Test
    fun 빈_예약_목록은_조회하지_않고_빈_답을_준다() {
        val overGrpc = terminalCheck(emptyList())

        assertThat(overGrpc.terminalReservationIdsList).isEmpty()
        assertThat(overGrpc.cancelledReservationIdsList).isEmpty()
        verifyNoInteractions(orderItemRepository, orderRepository)
    }

    @Test
    fun 배송_완료_항목은_저장소가_준_순서로_모든_값을_주고_구매자_id는_비워_둔다() {
        whenever(orderItemRepository.findDeliveredItemsBySellerAndPeriod(any(), any(), any())).thenReturn(
            listOf(
                item(21L, 5L, null, price = BigDecimal("10000.00"), quantity = 3),
                item(20L, 5L, null, price = BigDecimal("0.10"), quantity = 1)
            )
        )

        assertThat(runBlocking { grpc.findDeliveredItemsBySellerAndPeriod(periodRequest()) }).isEqualTo(
            orderItemListResponse {
                items += orderItemResponse {
                    id = 21L
                    orderId = 5L
                    sellerId = SELLER_USER_ID
                    productId = 121L
                    productName = "상품 21"
                    productPrice = "10000.00"
                    quantity = 3
                    totalPrice = "30000.00"
                }
                items += orderItemResponse {
                    id = 20L
                    orderId = 5L
                    sellerId = SELLER_USER_ID
                    productId = 120L
                    productName = "상품 20"
                    productPrice = "0.10"
                    quantity = 1
                    totalPrice = "0.10"
                }
            }
        )
    }

    @Test
    fun 배송_완료_항목의_금액은_지수_표기_없이_준다() {
        whenever(orderItemRepository.findDeliveredItemsBySellerAndPeriod(any(), any(), any()))
            .thenReturn(listOf(item(21L, 5L, null, price = BigDecimal("1E+4"), quantity = 1)))

        val item = runBlocking { grpc.findDeliveredItemsBySellerAndPeriod(periodRequest()) }.itemsList.single()

        assertThat(listOf(item.productPrice, item.totalPrice)).containsExactly("10000", "10000")
    }

    @Test
    fun 완료_환불은_저장소가_준_순서와_금액을_그대로_준다() {
        whenever(refundItemRepository.findSettlementRefundsBySellerAndPeriod(any(), any(), any())).thenReturn(
            listOf(
                refund(1L, BigDecimal("50000.00"), BigDecimal("3E+3")), refund(2L, BigDecimal("-3000.00")),
                refund(3L, BigDecimal("1E+4")), refund(4L, BigDecimal("50000.00"))
            )
        )

        assertThat(runBlocking { grpc.findCompletedRefundsBySellerAndPeriod(periodRequest()) }).isEqualTo(
            completedRefundListResponse {
                refunds += listOf(
                    Triple(1L, "50000.00", "3000"), Triple(2L, "-3000.00", "0"),
                    Triple(3L, "10000", "0"), Triple(4L, "50000.00", "0")
                ).map { (id, amount, fee) ->
                    completedRefundResponse {
                        refundId = id
                        refundAmount = amount
                        returnShippingFee = fee
                    }
                }
            }
        )
    }

    @Test
    fun 배송_완료_항목이나_완료_환불이_없으면_빈_목록이다() {
        whenever(orderItemRepository.findDeliveredItemsBySellerAndPeriod(any(), any(), any())).thenReturn(emptyList())
        whenever(refundItemRepository.findSettlementRefundsBySellerAndPeriod(any(), any(), any())).thenReturn(emptyList())

        assertThat(runBlocking { grpc.findDeliveredItemsBySellerAndPeriod(periodRequest()) }.itemsList).isEmpty()
        assertThat(runBlocking { grpc.findCompletedRefundsBySellerAndPeriod(periodRequest()) }.refundsList).isEmpty()
    }

    @Test
    fun 정산_기간은_앱_시간대가_UTC여도_한국_시각으로_읽어_소수_초까지_같은_시각으로_묻는다() {
        val applicationZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            runBlocking {
                grpc.findDeliveredItemsBySellerAndPeriod(periodRequest())
                grpc.findCompletedRefundsBySellerAndPeriod(periodRequest())
            }
        } finally {
            TimeZone.setDefault(applicationZone)
        }

        val startInUtc = LocalDateTime.of(2026, 11, 13, 15, 0)
        val endInUtc = LocalDateTime.of(2026, 11, 14, 14, 59, 59, 500_000_000)
        verify(orderItemRepository).findDeliveredItemsBySellerAndPeriod(SELLER_USER_ID, startInUtc, endInUtc)
        verify(refundItemRepository).findSettlementRefundsBySellerAndPeriod(SELLER_USER_ID, startInUtc, endInUtc)
    }

    private fun terminalCheck(reservationIds: List<String>) = runBlocking {
        grpc.checkOrdersTerminal(TerminalCheckRequest.newBuilder().addAllReservationIds(reservationIds).build())
    }

    private fun orderIdRequest(orderId: Long) = OrderIdRequest.newBuilder().setOrderId(orderId).build()

    private fun periodRequest() = SellerPeriodRequest.newBuilder()
        .setSellerUserId(SELLER_USER_ID)
        .setPeriodStart("2026-11-14T00:00:00")
        .setPeriodEnd("2026-11-14T23:59:59.5")
        .build()

    private fun order(id: Long, status: OrderStatus, totalAmount: BigDecimal = BigDecimal("10000")): Order {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = totalAmount)
        PATHS.getValue(status).forEach { order.advanceTo(it) }
        if (status == OrderStatus.REFUNDED) order.completeRefund()
        order.updatedAt = LocalDateTime.now().minusDays(365)
        ReflectionTestUtils.setField(order, "id", id)
        return order
    }

    private fun item(
        id: Long,
        orderId: Long,
        reservationId: String?,
        price: BigDecimal = BigDecimal("1000"),
        quantity: Int = 1
    ): OrderItem = OrderItem.create(
        orderId = orderId, sellerId = SELLER_USER_ID, productId = 100L + id,
        productName = "상품 $id", productPrice = price, quantity = quantity, reservationId = reservationId
    ).also { ReflectionTestUtils.setField(it, "id", id) }

    private fun refund(id: Long, amount: BigDecimal, fee: BigDecimal = BigDecimal.ZERO) = object : SettlementRefundProjection {
        override val refundId = id
        override val saleAmount = amount
        override val returnShippingFee = fee
    }

    companion object {
        private const val SELLER_USER_ID = 7L
        private const val BUYER_ID = 3L

        private val PATHS = mapOf(
            OrderStatus.CREATED to emptyList(),
            OrderStatus.PAYING to listOf(OrderStatus.PAYING),
            OrderStatus.CANCELLED to listOf(OrderStatus.CANCELLED),
            OrderStatus.REFUNDED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED),
            OrderStatus.PAID to listOf(OrderStatus.PAYING, OrderStatus.PAID)
        )
    }
}
