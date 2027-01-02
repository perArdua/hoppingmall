package com.hoppingmall.order.order.exception

import com.hoppingmall.common.ApiResponse
import com.hoppingmall.order.order.dto.response.OrderOutOfStockResponse
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class OrderOutOfStockExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(OrderOutOfStockException::class)
    fun handleOrderOutOfStock(ex: OrderOutOfStockException): ResponseEntity<ApiResponse<OrderOutOfStockResponse>> {
        log.warn("주문 재고 부족: code={}, shortStocks={}", ex.errorCode.code, ex.shortStocks)
        return ResponseEntity.status(ex.errorCode.status)
            .body(
                ApiResponse(
                    code = ex.errorCode.code,
                    message = ex.errorCode.message,
                    data = ex.shortStocks.takeIf { it.isNotEmpty() }?.let(::OrderOutOfStockResponse)
                )
            )
    }
}
