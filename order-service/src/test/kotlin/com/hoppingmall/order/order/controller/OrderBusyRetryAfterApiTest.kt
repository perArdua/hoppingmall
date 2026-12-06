package com.hoppingmall.order.order.controller

import com.hoppingmall.order.config.SecurityConfig
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.service.OrderCommandService
import com.hoppingmall.order.order.service.OrderQueryService
import com.hoppingmall.order.shipping.service.ShippingCommandService
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

@DisplayName("주문 혼잡 429 응답 API")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@WebMvcTest(controllers = [OrderController::class])
@Import(SecurityConfig::class)
class OrderBusyRetryAfterApiTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var orderCommandService: OrderCommandService

    @MockitoBean
    private lateinit var orderQueryService: OrderQueryService

    @MockitoBean
    private lateinit var shippingCommandService: ShippingCommandService

    @MockitoBean
    private lateinit var tracer: Tracer

    @Test
    fun 주문이_몰려_거절하면_429_ORD008과_함께_Retry_After를_준다() {
        whenever(orderCommandService.createOrder(eq(BUYER_ID), any())).thenThrow(OrderBusyException())

        mockMvc.post("/api/v1/orders") {
            header("X-User-Id", BUYER_ID.toString())
            header("x-user-role", "BUYER")
            header("Idempotency-Key", "busy-key-1")
            contentType = MediaType.APPLICATION_JSON
            content = """
                {"cart_item_ids":[1],
                 "shipping_address":{"recipient_name":"홍길동","recipient_phone":"010-1234-5678","zip_code":"12345","address":"서울"},
                 "expected_prices":[{"cart_item_id":1,"product_price":10000}]}
            """.trimIndent()
        }.andExpect {
            status { isTooManyRequests() }
            header { string("Retry-After", "1") }
            jsonPath("$.code") { value("ORD008") }
            jsonPath("$.data") { value(null) }
        }
    }

    companion object {
        private const val BUYER_ID = 1L
    }
}
