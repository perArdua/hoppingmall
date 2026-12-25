package com.hoppingmall.payment.internal

import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.dto.response.PaymentResponse
import com.hoppingmall.payment.payment.service.PaymentCommandService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/api/v1/payments")
class InternalPaymentController(
    private val paymentRepository: PaymentRepository,
    private val paymentCommandService: PaymentCommandService
) {

    @PostMapping("/by-order/{orderId}/cancel")
    fun cancelPaymentByOrderId(@PathVariable orderId: Long): ResponseEntity<PaymentResponse> {
        val payment = paymentRepository.findByActiveOrderId(orderId)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(paymentCommandService.cancelPaymentInternal(payment.id!!))
    }
}
