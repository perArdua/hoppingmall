package com.hoppingmall.order.internal

import com.hoppingmall.common.config.GatewayHeaderAuthenticationFilter
import com.hoppingmall.common.config.InternalTokenFilter
import com.hoppingmall.order.config.SecurityConfig
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.FilterType
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.math.BigDecimal
import java.util.Optional

@DisplayName("order-service의 내부 HTTP API")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@WebMvcTest(
    useDefaultFilters = false,
    includeFilters = [
        ComponentScan.Filter(
            type = FilterType.REGEX,
            pattern = ["com\\.hoppingmall\\.order\\.internal\\..*Controller"]
        )
    ]
)
@Import(
    SecurityConfig::class,
    GatewayHeaderAuthenticationFilter::class,
    InternalTokenFilter::class,
    InternalOrderCloseService::class,
    InternalOrderQueryService::class
)
class InternalApiPathsTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    @MockitoBean
    private lateinit var orderRepository: OrderRepository

    @MockitoBean
    private lateinit var orderItemRepository: OrderItemRepository

    @MockitoBean
    private lateinit var refundItemRepository: RefundItemRepository

    @MockitoBean
    private lateinit var refundRepository: RefundRepository

    @Test
    fun 내부_토큰이_있고_주문이_있어도_주문_요약을_묻는_주소는_404다() {
        givenOrder()

        mockMvc.get("/internal/api/v1/orders/42") {
            header("X-Internal-Token", internalToken)
        }.andExpect { status { isNotFound() } }
    }

    @Test
    fun 내부_토큰이_있어도_주문_끝남을_묻는_주소는_404다() {
        mockMvc.post("/internal/api/v1/orders/terminal-check") {
            header("X-Internal-Token", internalToken)
            contentType = MediaType.APPLICATION_JSON
            content = """{"reservation_ids":["rsv-a"]}"""
        }.andExpect { status { isNotFound() } }
    }

    @Test
    fun 내부_토큰이_있어도_배송_완료_항목과_완료_환불을_묻는_주소는_404다() {
        listOf("order-items/delivered", "refunds/completed").forEach { path ->
            mockMvc.get("/internal/api/v1/$path?sellerId=7&startDate=2026-11-14T00:00:00&endDate=2026-11-15T00:00:00") {
                header("X-Internal-Token", internalToken)
            }.andExpect { status { isNotFound() } }
        }
    }

    @Test
    fun 주문_취소_명령은_내부_토큰으로_그대로_취소한다() {
        val order = givenOrder()

        mockMvc.post("/internal/api/v1/orders/42/cancel") {
            header("X-Internal-Token", internalToken)
        }.andExpect { status { isOk() } }

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
    }

    @Test
    fun 주문_취소_명령은_내부_토큰이_없거나_틀리면_401이고_주문을_읽지_않는다() {
        mockMvc.post("/internal/api/v1/orders/42/cancel")
            .andExpect { status { isUnauthorized() } }
        mockMvc.post("/internal/api/v1/orders/42/cancel") {
            header("X-Internal-Token", "wrong-token")
        }.andExpect { status { isUnauthorized() } }

        verifyNoInteractions(orderRepository)
    }

    private fun givenOrder(): Order {
        val order = Order.create(buyerId = 7L, totalAmount = BigDecimal("15000"))
        ReflectionTestUtils.setField(order, "id", 42L)
        whenever(orderRepository.findById(42L)).thenReturn(Optional.of(order))
        whenever(orderRepository.save(order)).thenReturn(order)
        return order
    }
}
