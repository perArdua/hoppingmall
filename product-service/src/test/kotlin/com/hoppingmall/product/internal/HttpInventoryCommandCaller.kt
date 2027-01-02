package com.hoppingmall.product.internal

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.product.common.web.InventoryBusyExceptionHandler
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.service.InventoryCommandService
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration

class HttpInventoryCommandCaller(
    inventoryCommandService: InventoryCommandService,
    appliedRequestKeyGuard: AppliedRequestKeyGuard
) : InventoryCommandCaller {

    private val json = jacksonObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(InternalInventoryController(inventoryCommandService, appliedRequestKeyGuard))
        .setMessageConverters(MappingJackson2HttpMessageConverter(json))
        .setControllerAdvice(InventoryBusyExceptionHandler(), GlobalExceptionHandler())
        .build()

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

    fun send(path: String, body: Any?, headers: List<Pair<String, String>> = emptyList()): MockHttpServletResponse =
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
