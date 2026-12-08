package com.hoppingmall.order.order.exception

import com.hoppingmall.common.ApiResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class OrderBusyExceptionHandler(
    @Value("\${order.busy.retry-after-seconds:1}") private val retryAfterSeconds: Long
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(OrderBusyException::class)
    fun handleOrderBusy(ex: OrderBusyException): ResponseEntity<ApiResponse<Unit>> {
        log.warn("주문 혼잡: code={}, retryAfterSeconds={}", ex.errorCode.code, retryAfterSeconds)
        return ResponseEntity.status(ex.errorCode.status)
            .header(HttpHeaders.RETRY_AFTER, retryAfterSeconds.toString())
            .body(ApiResponse.failure(ex.errorCode))
    }
}
