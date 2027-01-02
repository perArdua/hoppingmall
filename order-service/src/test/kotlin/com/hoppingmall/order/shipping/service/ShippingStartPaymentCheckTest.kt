package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.BusinessException
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.controller.ShippingController
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.dto.request.ShippingStatusUpdateRequest
import com.hoppingmall.order.shipping.enum.ShippingStatus
import com.hoppingmall.order.shipping.exception.ShippingPaymentUnavailableExceptionHandler
import com.hoppingmall.order.support.confirmedStockWindow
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
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.math.BigDecimal
import java.util.Optional

@DisplayName("배송을 시작할 때의 결제 확인")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ShippingStartPaymentCheckTest {

    enum class Entry { BY_SHIPPING, BY_SHIPPING_AS_ADMIN, BY_ORDER, BY_ORDER_AS_ADMIN }

    private val shippingRepository: ShippingRepository = mock()
    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val paymentQueryPort: PaymentQueryPort = mock()
    private val transactionManager = mock<PlatformTransactionManager> {
        on { getTransaction(any()) } doReturn SimpleTransactionStatus()
    }
    private val service = ShippingCommandServiceImpl(
        shippingRepository, orderRepository, orderItemRepository, mock<RefundRepository>(), mock(), ObjectMapper(),
        paymentQueryPort, confirmedStockWindow(), transactionManager
    )

    private val order = order(OrderStatus.PAID)
    private val shipping = Shipping.create(
        orderId = ORDER_ID, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-1",
        recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울"
    ).also { ReflectionTestUtils.setField(it, "id", SHIPPING_ID) }

    @BeforeEach
    fun setUp() {
        val item = OrderItem.create(
            orderId = ORDER_ID, sellerId = SELLER_ID, productId = 100L,
            productName = "상품", productPrice = BigDecimal("50000"), quantity = 1
        )
        ReflectionTestUtils.setField(item, "id", 7L)
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.findByOrderId(ORDER_ID)).thenReturn(listOf(item))
        whenever(orderItemRepository.findByOrderIdInAndSellerId(listOf(ORDER_ID), SELLER_ID)).thenReturn(listOf(item))
        whenever(orderItemRepository.existsByOrderIdAndSellerId(ORDER_ID, SELLER_ID)).thenReturn(true)
        whenever(shippingRepository.findOrderIdById(SHIPPING_ID)).thenReturn(ORDER_ID)
        whenever(shippingRepository.findById(SHIPPING_ID)).thenReturn(Optional.of(shipping))
        whenever(shippingRepository.findAllByOrderIdOrderById(ORDER_ID)).thenReturn(listOf(shipping))
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 주문이_결제_완료인_것을_본_뒤_트랜잭션을_열기_전에_결제를_묻고_성공이면_시작한다(entry: Entry) {
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn("SUCCESS")

        start(entry)

        assertThat(shipping.status).isEqualTo(ShippingStatus.IN_TRANSIT)
        assertThat(order.status).isEqualTo(OrderStatus.SHIPPED)
        inOrder(orderRepository, paymentQueryPort, transactionManager) {
            verify(orderRepository).findById(ORDER_ID)
            verify(paymentQueryPort).findStatusAfterRunningChange(ORDER_ID)
            verify(transactionManager).getTransaction(any())
            verify(orderRepository).lockById(ORDER_ID)
            verify(orderRepository).findById(ORDER_ID)
        }
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 결제가_성공이_아니거나_없으면_SHP008로_거절한다(entry: Entry) {
        listOf("CANCELLED", "REFUNDED", "FAILED", "PENDING", null).forEach { status ->
            whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn(status)

            assertThat(codeOf { start(entry) }).`as`("결제 %s", status).isEqualTo("SHP008")
            assertThat(order.status).isEqualTo(OrderStatus.PAID)
            ReflectionTestUtils.setField(shipping, "status", ShippingStatus.PREPARING)
        }
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 결제를_물을_수_없으면_시작하지_않고_SHP009로_거절한다(entry: Entry) {
        givenPaymentUnavailable()

        assertThat(codeOf { start(entry) }).isEqualTo("SHP009")
        assertThat(order.status).isEqualTo(OrderStatus.PAID)
    }

    @ParameterizedTest
    @EnumSource(Entry::class)
    fun 결제를_묻기_전에는_결제_완료가_아니었던_주문은_잠근_뒤_결제_완료가_되어_있어도_ORD003으로_거절한다(entry: Entry) {
        whenever(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order(OrderStatus.PAYING)), Optional.of(order))

        assertThat(codeOf { start(entry) }).isEqualTo("ORD003")
        assertThat(order.status).isEqualTo(OrderStatus.PAID)
        verifyNoInteractions(paymentQueryPort)
    }

    @Test
    fun 그_주문의_판매자가_아니면_결제를_묻지_않고_거절한다() {
        assertThat(codeOf { service.updateStatusByOrderAsSeller(OTHER_SELLER_ID, ORDER_ID, OrderStatus.SHIPPED) }).isNotNull()
        assertThat(codeOf { move(OTHER_SELLER_ID, ShippingStatus.IN_TRANSIT) }).isEqualTo("SHP004")

        verifyNoInteractions(paymentQueryPort)
    }

    @Test
    fun 배송_완료와_실패는_결제를_묻지_않는다() {
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID)).thenReturn("SUCCESS")
        start(Entry.BY_SHIPPING)

        givenPaymentUnavailable()
        move(SELLER_ID, ShippingStatus.FAILED)

        assertThat(shipping.status).isEqualTo(ShippingStatus.FAILED)
        assertThat(order.status).isEqualTo(OrderStatus.PAID)
    }

    @Test
    fun 결제를_물을_수_없을_때의_응답은_503과_Retry_After다() {
        givenPaymentUnavailable()
        val principal = UserPrincipal.of(SELLER_ID, "SELLER")
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
        val mockMvc = MockMvcBuilders.standaloneSetup(ShippingController(service, mock<ShippingQueryService>()))
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setControllerAdvice(ShippingPaymentUnavailableExceptionHandler())
            .build()

        mockMvc.patch("/api/v1/shipping/$SHIPPING_ID/status") {
            header("Idempotency-Key", "start-1")
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_TRANSIT"}"""
        }.andExpect {
            status { isServiceUnavailable() }
            header { string("Retry-After", "5") }
            jsonPath("$.code") { value("SHP009") }
            jsonPath("$.message") { value("결제 상태를 지금 확인할 수 없어 배송을 시작하지 않았습니다. 잠시 후 다시 시도해 주세요.") }
        }
        verify(orderRepository, never()).save(any<Order>())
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

    private fun givenPaymentUnavailable() {
        whenever(paymentQueryPort.findStatusAfterRunningChange(ORDER_ID))
            .thenThrow(PaymentQueryUnavailableException("결제 응답 없음", RuntimeException()))
    }

    private fun codeOf(action: () -> Unit): String? = (catchThrowable(action) as? BusinessException)?.errorCode?.code

    private fun order(status: OrderStatus): Order =
        Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("50000")).also {
            ReflectionTestUtils.setField(it, "id", ORDER_ID)
            it.updateStatus(OrderStatus.PAYING)
            if (status == OrderStatus.PAID) it.updateStatus(OrderStatus.PAID)
        }

    companion object {
        private const val ORDER_ID = 10L
        private const val SHIPPING_ID = 3L
        private const val BUYER_ID = 1L
        private const val SELLER_ID = 5L
        private const val OTHER_SELLER_ID = 6L
        private const val ADMIN_ID = 99L
    }
}
