package com.hoppingmall.product.internal

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.product.common.web.InventoryBusyExceptionHandler
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration

@DisplayName("HTTP로 받는 재고 명령이 지키는 약속")
class HttpInventoryCommandEntryContractTest : InventoryCommandEntryContract() {

    private val json = jacksonObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(InternalInventoryController(inventoryCommandService, appliedRequestKeyGuard))
        .setMessageConverters(MappingJackson2HttpMessageConverter(json))
        .setControllerAdvice(InventoryBusyExceptionHandler(), GlobalExceptionHandler())
        .build()

    override val caller = object : InventoryCommandCaller {
        override fun reserve(items: List<Pair<Long, Int>>, requestKey: String?, budget: Duration?): CallerAnswer {
            val body = items.map { mapOf("product_id" to it.first, "quantity" to it.second) }
            val headers = listOfNotNull(
                requestKey?.let { "X-Reservation-Request-Key" to it },
                budget?.let { "X-Reserve-Budget-Ms" to it.toMillis().toString() }
            )
            return answerOf(send("batch-reserve", body, headers)) { CallerAnswer.Reserved(json.readValue(it)) }
        }

        override fun confirm(reservationIds: List<String>): CallerAnswer =
            answerOf(send("reservations/batch-confirm", reservationIds)) {
                CallerAnswer.Confirmed(json.readTree(it).path("confirmed").booleanValue())
            }

        override fun cancel(reservationIds: List<String>): CallerAnswer =
            answerOf(send("reservations/batch-cancel", reservationIds)) { CallerAnswer.Done }

        override fun cancelConfirmed(reservationIds: List<String>): CallerAnswer =
            answerOf(send("reservations/batch-cancel-confirmed", reservationIds)) { CallerAnswer.Done }

        override fun increase(productId: Long, quantity: Int, requestKey: String?): CallerAnswer =
            answerOf(send("$productId/increase?quantity=$quantity", null, listOfNotNull(requestKey?.let { "X-Request-Key" to it }))) {
                CallerAnswer.Done
            }
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 거절_코드마다_주문_쪽_어댑터가_갈라_보는_상태로_답한다(refusal: Refusal) {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw refusal.exception() }

        val status = send("batch-reserve", listOf(mapOf("product_id" to 1, "quantity" to 1)), listOf("X-Reservation-Request-Key" to "key-1")).status

        assertThat(status).isEqualTo(
            when (refusal) {
                Refusal.BUSY, Refusal.BUDGET_EXCEEDED -> 429
                Refusal.REQUEST_KEY_REUSED, Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> 409
                Refusal.INVENTORY_NOT_FOUND -> 404
                Refusal.SOLD_OUT, Refusal.INVALID_QUANTITY, Refusal.INVALID_STOCK_CHANGE_QUANTITY,
                Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_INCREASE_KEY -> 400
            }
        )
    }

    private fun send(path: String, body: Any?, headers: List<Pair<String, String>> = emptyList()): MockHttpServletResponse =
        mockMvc.post("/internal/api/v1/inventory/$path") {
            headers.forEach { (name, value) -> header(name, value) }
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = json.writeValueAsString(body)
            }
        }.andReturn().response

    private fun answerOf(response: MockHttpServletResponse, whenOk: (String) -> CallerAnswer): CallerAnswer = when (response.status) {
        200 -> whenOk(response.contentAsString)
        in 400..499 -> CallerAnswer.Refused(json.readTree(response.contentAsByteArray).path("code").textValue())
        else -> CallerAnswer.Failed
    }
}
