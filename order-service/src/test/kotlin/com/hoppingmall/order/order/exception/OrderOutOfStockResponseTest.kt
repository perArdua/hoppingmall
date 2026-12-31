package com.hoppingmall.order.order.exception

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.InventorySoldOutException
import com.hoppingmall.order.port.OrderStockReservation
import com.hoppingmall.order.port.ShortStock
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime
import java.time.ZoneId

@DisplayName("주문 재고 부족 응답 검증")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderOutOfStockResponseTest {

    private val handler = OrderOutOfStockExceptionHandler()

    private val objectMapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    @Test
    fun 재고_부족은_409와_ORD007로_상품마다_결제를_기다리는_수량과_풀리는_시각을_돌려준다() {
        val heldUntil = LocalDateTime.of(2027, 1, 1, 9, 30)
        val refused = refusedWith(
            ShortStock(100L, 3, true, heldUntil.atZone(ZoneId.systemDefault()).toInstant()),
            ShortStock(200L, 0, false, null)
        )

        val response = handler.handleOrderOutOfStock(refused)

        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(objectMapper.readTree(objectMapper.writeValueAsString(response.body))).isEqualTo(
            objectMapper.readTree(
                """
                {"code":"ORD007","message":"${refused.errorCode.message}","data":{"items":[
                    {"product_id":100,"may_return":true,"held_quantity":3,"held_until":"2027-01-01T09:30:00"},
                    {"product_id":200,"may_return":false,"held_quantity":0,"held_until":null}
                ]}}
                """
            )
        )
    }

    @Test
    fun 공통_예외_처리보다_먼저_받아_컨트롤러의_응답에도_돌아올_수_있는_재고가_담긴다() {
        val refused = refusedWith(ShortStock(100L, 3, true, null))
        val mockMvc = MockMvcBuilders.standaloneSetup(RefusingController(refused))
            .setControllerAdvice(GlobalExceptionHandler(), handler)
            .build()

        mockMvc.get("/refused").andExpect {
            status { isConflict() }
            jsonPath("$.data.items.length()") { value(1) }
        }
    }

    @Test
    fun 상품_쪽이_알려_주지_않으면_본문이_예전과_같다() {
        val refused = refusedWith()

        val body = handler.handleOrderOutOfStock(refused).body

        assertThat(objectMapper.writeValueAsString(body))
            .isEqualTo(objectMapper.writeValueAsString(GlobalExceptionHandler().handleBusinessException(refused).body))
    }

    @RestController
    private class RefusingController(private val refused: OrderOutOfStockException) {
        @GetMapping("/refused")
        fun refuse(): Unit = throw refused
    }

    private fun refusedWith(vararg shortStocks: ShortStock): OrderOutOfStockException {
        val port = mock<InventoryCommandPort> {
            on { batchReserveStock(any()) } doThrow InventorySoldOutException(shortStocks.toList())
        }
        return assertThrows { OrderStockReservation(port).reserveStock(listOf(100L to 1)) }
    }
}
