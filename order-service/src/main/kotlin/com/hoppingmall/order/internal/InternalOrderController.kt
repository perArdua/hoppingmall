package com.hoppingmall.order.internal

import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/api/v1")
class InternalOrderController(
    private val internalOrderCloseService: InternalOrderCloseService
) {

    @PostMapping("/orders/{orderId}/cancel")
    fun cancelOrder(@PathVariable orderId: Long): ResponseEntity<Void> =
        when (internalOrderCloseService.close(orderId)) {
            InternalOrderCloseService.OrderClosing.CLOSED,
            InternalOrderCloseService.OrderClosing.ALREADY_CLOSED -> ResponseEntity.ok().build()
            InternalOrderCloseService.OrderClosing.NO_ORDER -> ResponseEntity.notFound().build()
        }
}
