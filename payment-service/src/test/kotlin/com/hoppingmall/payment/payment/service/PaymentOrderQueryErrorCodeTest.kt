package com.hoppingmall.payment.payment.service

import com.hoppingmall.common.BusinessException
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.payment.dto.request.PaymentRequest
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.support.FakeOrderSummaryQueryPort
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.http.HttpStatus
import java.math.BigDecimal

@DisplayName("주문 조회 결과가 결제 요청의 응답이 되는 모양")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentOrderQueryErrorCodeTest {

    private val orderSummaryQueryPort = FakeOrderSummaryQueryPort()

    private val service = PaymentCommandServiceImpl(
        mock(),
        mock(),
        mock(),
        mock(),
        mock(),
        PaymentMetrics(SimpleMeterRegistry()),
        mock(),
        orderSummaryQueryPort,
        mock(),
        mock()
    )

    @Test
    fun 없는_주문이면_404_PAY007로_답한다() {
        assertAnswers(HttpStatus.NOT_FOUND, "PAY007")
    }

    @Test
    fun 주문_조회가_실패하면_503_PAY008로_답한다() {
        orderSummaryQueryPort.unavailable = true

        assertAnswers(HttpStatus.SERVICE_UNAVAILABLE, "PAY008")
    }

    private fun assertAnswers(status: HttpStatus, code: String) {
        val request = PaymentRequest(orderId = 7L, amount = BigDecimal("30000.00"), method = PaymentMethod.CREDIT_CARD)
        val thrown = catchThrowable { service.processPayment(request, 10L) }

        assertThat(thrown).isInstanceOf(BusinessException::class.java)
        val response = GlobalExceptionHandler().handleBusinessException(thrown as BusinessException)
        assertThat(response.statusCode).isEqualTo(status)
        assertThat(response.body!!.code).isEqualTo(code)
    }
}
