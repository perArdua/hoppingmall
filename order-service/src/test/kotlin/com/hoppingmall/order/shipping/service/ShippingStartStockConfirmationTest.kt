package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.BusinessException
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OpenStockConfirmation
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.service.StockConfirmationWindow
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.shipping.controller.ShippingController
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.shipping.exception.ShippingStockNotConfirmedExceptionHandler
import com.hoppingmall.order.support.stubTransactionManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.Optional

@DisplayName("배송을 시작할 때의 재고 확정 확인")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ShippingStartStockConfirmationTest {

    enum class Entry { BY_SHIPPING, BY_SHIPPING_AS_ADMIN, BY_ORDER, BY_ORDER_AS_ADMIN }

    private val shippingRepository: ShippingRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val refundRepository: RefundRepository = mock()
    private val sagaEventLogRepository: SagaEventLogRepository = mock()
    private val paymentQueryPort: PaymentQueryPort = mock()
    private val service = ShippingCommandServiceImpl(
        shippingRepository, orderRepository, orderItemRepository, refundRepository, mock(), ObjectMapper(), paymentQueryPort,
        StockConfirmationWindow(sagaEventLogRepository, firstDelayMs = 10_000, retryMaxMs = 60_000, scanIntervalMs = 5_000),
        stubTransactionManager()
    )

    private val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000")).also {
        ReflectionTestUtils.setField(it, "id", ORDER_ID)
        it.updateStatus(OrderStatus.PAYING)
        it.updateStatus(OrderStatus.PAID)
    }
    private val shipping = Shipping.create(
        orderId = ORDER_ID, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-1",
        recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울"
    ).also { ReflectionTestUtils.setField(it, "id", SHIPPING_ID) }

    @BeforeEach
    fun setUp() {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.existsByOrderIdAndSellerId(ORDER_ID, SELLER_ID)).thenReturn(true)
        whenever(shippingRepository.findOrderIdById(SHIPPING_ID)).thenReturn(ORDER_ID)
        whenever(shippingRepository.findById(SHIPPING_ID)).thenReturn(Optional.of(shipping))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping))
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn("SUCCESS")
        givenItems("rsv-a")
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 재고_확정을_기다리면_주문을_잠근_뒤에_확인하고_SHP010으로_거절한다(entry: Entry) {
        givenOpenConfirmation()

        assertThat(codeOf { start(entry) }).isEqualTo("SHP010")

        assertThat(order.status).isEqualTo(OrderStatus.PAID)
        inOrder(orderRepository, sagaEventLogRepository) {
            verify(orderRepository).lockById(ORDER_ID)
            verify(sagaEventLogRepository).findOpenStockConfirmation(ORDER_ID)
        }
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 기다리는_재고_확정이_없으면_시작한다(entry: Entry) {
        start(entry)

        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
    }

    @Test
    fun 예약한_상품이_하나도_없는_주문은_재고_확정_행이_열려_있어도_시작한다() {
        givenOpenConfirmation()
        givenItems(null, null)

        start(Entry.BY_SHIPPING)

        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
    }

    @Test
    fun 예약한_상품이_하나라도_있으면_재고_확정을_기다린다() {
        givenOpenConfirmation()
        givenItems(null, "rsv-b")

        assertThat(codeOf { start(Entry.BY_SHIPPING) }).isEqualTo("SHP010")
    }

    @Test
    fun 전체_환불된_주문은_재고_확정을_기다려도_SHP007로_거절한다() {
        givenOpenConfirmation()
        whenever(refundRepository.existsByOrderIdAndStatusAndIsFullRefundTrueAndDeletedAtIsNull(ORDER_ID, RefundStatus.COMPLETED))
            .thenReturn(true)

        assertThat(codeOf { start(Entry.BY_SHIPPING) }).isEqualTo("SHP007")
    }

    @Test
    fun 결제가_유효하지_않으면_재고_확정을_기다려도_SHP008로_거절한다() {
        givenOpenConfirmation()
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn("CANCELLED")

        assertThat(codeOf { start(Entry.BY_SHIPPING) }).isEqualTo("SHP008")
    }

    @Test
    fun 결제를_물을_수_없어도_재고_확정을_기다리는_중이면_SHP010으로_거절한다() {
        givenOpenConfirmation()
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID))
            .thenThrow(PaymentQueryUnavailableException("결제 응답 없음", RuntimeException()))

        assertThat(codeOf { start(Entry.BY_SHIPPING) }).isEqualTo("SHP010")
    }

    @Test
    fun 시간_초과로_취소하기로_정해진_주문은_예약이_있으면_SHP010_없으면_ORD003으로_거절한다() {
        givenOpenConfirmation()
        whenever(orderRepository.isHeldBySagaTimeout(ORDER_ID)).thenReturn(true)

        assertThat(codeOf { start(Entry.BY_SHIPPING) }).isEqualTo("SHP010")

        ReflectionTestUtils.setField(shipping, "status", ShippingStatus.PREPARING)
        givenItems(null)
        assertThat(codeOf { start(Entry.BY_SHIPPING) }).isEqualTo("ORD003")
    }

    @Test
    fun 배송_완료와_실패는_재고_확정을_보지_않는다() {
        start(Entry.BY_SHIPPING)
        givenOpenConfirmation()

        move(SELLER_ID, ShippingStatus.FAILED)

        assertThat(order.status).isEqualTo(OrderStatus.PAID)
    }

    @Test
    fun 거절_응답은_409와_Retry_After이고_보내지_말라는_말과_다음에_일어날_일을_알려_준다() {
        givenOpenConfirmation()
        val principal = UserPrincipal.of(SELLER_ID, "SELLER")
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
        val mockMvc = MockMvcBuilders.standaloneSetup(ShippingController(service, mock<ShippingQueryService>()))
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(ShippingStockNotConfirmedExceptionHandler())
            .build()

        mockMvc.patch("/api/v1/shipping/$SHIPPING_ID/status") {
            header("Idempotency-Key", "start-1")
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_TRANSIT"}"""
        }.andExpect {
            status { isConflict() }
            header { string("Retry-After", "60") }
            jsonPath("$.code") { value("SHP010") }
            jsonPath("$.message") {
                value("재고가 아직 확정되지 않아 배송을 시작할 수 없습니다. 상품을 아직 보내지 마세요. 재고가 확정되면 배송을 시작할 수 있고, 확정되지 않으면 주문이 자동으로 취소됩니다.")
            }
        }
    }

    private fun givenOpenConfirmation() {
        val open = object : OpenStockConfirmation {
            override val createdAt: LocalDateTime? = LocalDateTime.now().minusMinutes(10)
            override val nextConfirmAt: LocalDateTime? = null
        }
        whenever(sagaEventLogRepository.findOpenStockConfirmation(ORDER_ID)).thenReturn(open)
    }

    private fun givenItems(vararg reservationIds: String?) {
        val items = reservationIds.mapIndexed { index, reservationId ->
            OrderItem.create(
                orderId = ORDER_ID, sellerId = SELLER_ID, productId = 100L + index,
                productName = "상품", productPrice = BigDecimal("50000"), quantity = 1, reservationId = reservationId
            ).also { ReflectionTestUtils.setField(it, "id", 7L + index) }
        }
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(items)
        whenever(orderItemRepository.findByOrderIdInAndSellerId(listOf(ORDER_ID), SELLER_ID)).thenReturn(items)
    }

    private fun start(entry: Entry) {
        when (entry) {
            Entry.BY_SHIPPING -> move(SELLER_ID, ShippingStatus.IN_TRANSIT)
            Entry.BY_SHIPPING_AS_ADMIN -> move(ADMIN_ID, ShippingStatus.IN_TRANSIT, isAdmin = true)
            Entry.BY_ORDER -> service.updateStatusByOrderAsSeller(SELLER_ID, ORDER_ID, OrderStatus.SHIPPED)
            Entry.BY_ORDER_AS_ADMIN -> service.updateStatusByOrder(ADMIN_ID, ORDER_ID, OrderStatus.SHIPPED, true)
        }
    }

    private fun move(userId: Long, status: ShippingStatus, isAdmin: Boolean = false) {
        service.updateShippingStatus(userId, SHIPPING_ID, ShippingStatusUpdateRequest(status), isAdmin)
    }

    private fun codeOf(action: () -> Unit): String? = (catchThrowable(action) as? BusinessException)?.errorCode?.code

    companion object {
        private const val ORDER_ID = 10L
        private const val SHIPPING_ID = 3L
        private const val BUYER_ID = 1L
        private const val SELLER_ID = 5L
        private const val ADMIN_ID = 99L
    }
}
