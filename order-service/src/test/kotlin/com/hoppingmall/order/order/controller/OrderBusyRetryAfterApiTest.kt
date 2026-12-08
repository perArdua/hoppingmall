package com.hoppingmall.order.order.controller

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderBusyExceptionHandler
import com.hoppingmall.order.order.service.OrderCommandService
import com.hoppingmall.order.order.service.OrderQueryService
import com.hoppingmall.order.shipping.service.ShippingCommandService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

@DisplayName("주문 혼잡 429 응답 API")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderBusyRetryAfterApiTest {

    private val orderCommandService: OrderCommandService = mock()

    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        val controller = OrderController(orderCommandService, mock<OrderQueryService>(), mock<ShippingCommandService>())
        val snakeCase = Jackson2ObjectMapperBuilder.json()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build<com.fasterxml.jackson.databind.ObjectMapper>()
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setMessageConverters(MappingJackson2HttpMessageConverter(snakeCase))
            .setControllerAdvice(GlobalExceptionHandler(), OrderBusyExceptionHandler(RETRY_AFTER_SECONDS))
            .build()
        val principal = UserPrincipal.of(BUYER_ID, "BUYER")
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun 주문이_몰려_거절하면_429_ORD008과_함께_Retry_After를_준다() {
        whenever(orderCommandService.createOrder(eq(BUYER_ID), any())).thenThrow(OrderBusyException())

        mockMvc.post("/api/v1/orders") {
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
        private const val RETRY_AFTER_SECONDS = 1L
    }
}
