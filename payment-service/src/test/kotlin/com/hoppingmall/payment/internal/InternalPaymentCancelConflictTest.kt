package com.hoppingmall.payment.internal

import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.exception.PaymentCancelInProgressException
import com.hoppingmall.payment.payment.service.PaymentCommandService
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

@DisplayName("주문별 결제 취소 내부 API의 결제 진행 중 응답")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InternalPaymentCancelConflictTest {

    private val paymentRepository = mock<PaymentRepository>()
    private val paymentCommandService = mock<PaymentCommandService>()
    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(InternalPaymentController(paymentRepository, paymentCommandService))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    @Test
    fun 결제가_진행_중인_주문의_취소는_주문_서비스가_가려_읽는_409_PAY013으로_답한다() {
        val payment = mock<Payment>()
        whenever(payment.id).thenReturn(PAYMENT_ID)
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(payment)
        whenever(paymentCommandService.cancelPaymentInternal(PAYMENT_ID)).thenThrow(PaymentCancelInProgressException())

        mockMvc.perform(post("/internal/api/v1/payments/by-order/{orderId}/cancel", ORDER_ID))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("PAY013"))
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val PAYMENT_ID = 100L
    }
}
