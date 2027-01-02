package com.hoppingmall.payment.internal

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.service.PaymentCommandService
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class HttpPaymentCommandCaller(
    paymentRepository: PaymentRepository,
    paymentCommandService: PaymentCommandService
) : PaymentCommandCaller {

    private val json = jacksonObjectMapper().findAndRegisterModules()
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(InternalPaymentController(paymentRepository, paymentCommandService))
        .setMessageConverters(MappingJackson2HttpMessageConverter(json))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    override fun cancelByOrder(orderId: Long): CallerAnswer {
        val response = send(orderId)
        return when (response.status) {
            200 -> CallerAnswer.Cancelled
            404 -> CallerAnswer.NoPayment
            in 400..499 -> CallerAnswer.Refused(json.readTree(response.contentAsByteArray).path("code").textValue())
            else -> CallerAnswer.Failed
        }
    }

    fun send(orderId: Long): MockHttpServletResponse =
        mockMvc.post("/internal/api/v1/payments/by-order/$orderId/cancel").andReturn().response
}
