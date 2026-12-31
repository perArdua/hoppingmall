package com.hoppingmall.order.internal

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.config.InternalTokenFilter
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder

class HttpOrderCommandCaller(controller: InternalOrderController) : OrderCommandCaller {

    private val json = jacksonObjectMapper().findAndRegisterModules()
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(controller)
        .setMessageConverters(MappingJackson2HttpMessageConverter(json))
        .setControllerAdvice(GlobalExceptionHandler())
        .addFilters<StandaloneMockMvcBuilder>(InternalTokenFilter(TOKEN))
        .build()

    override fun close(orderId: Long, trusted: Boolean): CallerAnswer {
        val response = send(orderId, trusted)
        return when (response.status) {
            200 -> CallerAnswer.Closed
            401 -> CallerAnswer.NotTrusted
            404 -> CallerAnswer.NoOrder
            in 400..499 -> CallerAnswer.Refused(json.readTree(response.contentAsByteArray).path("code").textValue())
            else -> CallerAnswer.Failed
        }
    }

    fun send(orderId: Long, trusted: Boolean = true): MockHttpServletResponse =
        mockMvc.post("/internal/api/v1/orders/$orderId/cancel") {
            if (trusted) header("X-Internal-Token", TOKEN)
        }.andReturn().response

    private companion object {
        const val TOKEN = "test-internal-token"
    }
}
