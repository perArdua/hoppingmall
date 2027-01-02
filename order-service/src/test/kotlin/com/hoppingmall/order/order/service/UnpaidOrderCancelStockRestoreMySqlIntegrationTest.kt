package com.hoppingmall.order.order.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.controller.OrderController
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.shipping.service.ShippingCommandService
import com.hoppingmall.order.support.ProductStockServer
import com.hoppingmall.order.support.StockRestoreMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.setup.MockMvcBuilders

@DisplayName("결제 전 주문 취소 중 product가 닿지 않을 때의 재고 복원 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class UnpaidOrderCancelStockRestoreMySqlIntegrationTest : StockRestoreMySqlTestSupport() {

    private val mockMvc: MockMvc by lazy {
        val snakeCase = Jackson2ObjectMapperBuilder.json()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build<ObjectMapper>()
        MockMvcBuilders
            .standaloneSetup(OrderController(orderCommandService, mock<OrderQueryService>(), mock<ShippingCommandService>()))
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setMessageConverters(MappingJackson2HttpMessageConverter(snakeCase))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun 자동_취소_때_product가_닿지_않았어도_돌아온_뒤에는_예약이_취소되고_재고가_돌아온다() {
        val orderId = savePayingOrder()
        ageOrder(orderId)

        productServer.stop()
        orderTimeoutScheduler.checkTimedOutOrders()
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(productServer.received).isEmpty()

        runSchedulerAfterProductIsBack(orderId)

        assertReservationCancelled()
    }

    @Test
    fun 사용자_취소_때_product가_닿지_않아도_취소가_받아들여졌으면_성공으로_답한다() {
        val orderId = savePayingOrder()

        productServer.stop()
        val answer = cancelAsBuyer(orderId)

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED.name)
        assertThat(answer).`as`("CANCELLED로 커밋된 주문의 취소 응답").startsWith("200 ")
    }

    @Test
    fun 사용자_취소_때_product가_닿지_않았어도_돌아온_뒤에는_예약이_취소되고_재고가_돌아온다() {
        val orderId = savePayingOrder()

        productServer.stop()
        val first = cancelAsBuyer(orderId)
        productServer.start()
        resetCircuitBreakers()
        val second = cancelAsBuyer(orderId)
        runSchedulerAfterProductIsBack(orderId)

        assertThat(productServer.reservationStatus(RESERVATION_ID))
            .`as`("첫 취소 응답 [%s], 두 번째 취소 응답 [%s], product가 받은 요청 %s", first, second, productServer.received)
            .isEqualTo("CANCELLED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    @Test
    fun 예약_취소가_반영됐지만_답을_잃은_자동_취소는_재고를_한_번만_돌린다() {
        val orderId = savePayingOrder()
        ageOrder(orderId)
        productServer.answerNext(ProductStockServer.Answer.APPLY_AND_LOSE_ANSWER)

        orderTimeoutScheduler.checkTimedOutOrders()
        runSchedulerAfterProductIsBack(orderId)

        assertReservationCancelled()
    }

    private fun savePayingOrder(): Long =
        saveOrder(OrderStatus.PAYING, OrderedItem(PRODUCT_A, 3, RESERVATION_ID, "CLAIMED"))

    private fun runSchedulerAfterProductIsBack(orderId: Long) {
        productServer.start()
        resetCircuitBreakers()
        repeat(SCHEDULER_ROUNDS) {
            ageOrder(orderId)
            orderTimeoutScheduler.checkTimedOutOrders()
            runStockRestorationWhenDue()
        }
    }

    private fun assertReservationCancelled() {
        assertThat(productServer.reservationStatus(RESERVATION_ID))
            .`as`("product가 돌아온 뒤 스케줄러가 %d번 돈 다음의 예약, product가 받은 요청 %s", SCHEDULER_ROUNDS, productServer.received)
            .isEqualTo("CANCELLED")
        assertStockRestoredOnce(PRODUCT_A)
    }

    private fun cancelAsBuyer(orderId: Long): String {
        val principal = UserPrincipal.of(BUYER_ID, "BUYER")
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
        val response = mockMvc.patch("/api/v1/orders/$orderId/cancel").andReturn().response
        return "${response.status} ${response.getContentAsString(Charsets.UTF_8)}"
    }

    companion object {
        private const val RESERVATION_ID = "rsv-unpaid"
        private const val SCHEDULER_ROUNDS = 3
    }
}
