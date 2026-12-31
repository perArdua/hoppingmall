package com.hoppingmall.product.internal

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class HttpRefundStatisticsCaller(
    productStatisticsCommandService: ProductStatisticsCommandService,
    appliedRequestKeyGuard: AppliedRequestKeyGuard
) : RefundStatisticsCaller {

    private val json = jacksonObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(InternalProductStatisticsController(productStatisticsCommandService, appliedRequestKeyGuard))
        .setMessageConverters(MappingJackson2HttpMessageConverter(json))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    override fun refund(
        productId: Long,
        quantity: Long?,
        amount: String?,
        productPrice: String?,
        requestKey: String?
    ): CallerAnswer {
        val response = mockMvc.post("/internal/api/v1/product-statistics/$productId/refund") {
            quantity?.let { param("quantity", it.toString()) }
            amount?.let { param("amount", it) }
            requestKey?.let { header("X-Request-Key", it) }
            contentType = MediaType.APPLICATION_JSON
            content = json.writeValueAsString(mapOf("product_price" to productPrice))
        }.andReturn().response
        return when (response.status) {
            200 -> CallerAnswer.Done
            in 400..499 -> CallerAnswer.Refused(json.readTree(response.contentAsByteArray).path("code").textValue())
            else -> CallerAnswer.Failed
        }
    }
}
