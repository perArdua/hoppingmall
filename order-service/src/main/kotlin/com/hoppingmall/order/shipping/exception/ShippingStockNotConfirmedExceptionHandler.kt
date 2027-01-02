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
class ShippingStockNotConfirmedExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ShippingStockNotConfirmedException::class)
    fun handleStockNotConfirmed(ex: ShippingStockNotConfirmedException): ResponseEntity<ApiResponse<Unit>> {
        log.warn("재고 확정 전 배송 시작 거절: code={}, retryAfterSeconds={}", ex.errorCode.code, ex.retryAfterSeconds)
        return ResponseEntity.status(ex.errorCode.status)
            .header(HttpHeaders.RETRY_AFTER, ex.retryAfterSeconds.toString())
            .body(ApiResponse.failure(ex.errorCode))
    }
}
