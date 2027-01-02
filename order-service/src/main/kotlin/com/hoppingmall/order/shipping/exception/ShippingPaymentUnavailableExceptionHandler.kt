package com.hoppingmall.order.shipping.exception

import com.hoppingmall.common.ApiResponse
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class ShippingPaymentUnavailableExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ShippingPaymentUnavailableException::class)
    fun handlePaymentUnavailable(ex: ShippingPaymentUnavailableException): ResponseEntity<ApiResponse<Unit>> {
        log.warn("결제를 확인하지 못해 배송 시작 거절: code={}", ex.errorCode.code)
        return ResponseEntity.status(ex.errorCode.status)
            .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
            .body(ApiResponse.failure(ex.errorCode))
    }

    companion object {
        private const val RETRY_AFTER_SECONDS = "5"
    }
}
