package com.hoppingmall.order.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig

@DisplayName("gRPC로 보내는 결제 취소 명령이 지키는 약속")
@SpringJUnitConfig(classes = [GrpcPaymentCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class GrpcPaymentCommandPortContractTest : PaymentCommandPortContract() {

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_FAILED이고_다시_보내지_않으며_서킷은_세지_않는다() {
        callee.willAnswer(CommandKind.CANCEL_PAYMENT, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        assertThat(port.cancelPayment(7L)).isEqualTo(PaymentCancellationResult.FAILED)

        assertThat(callee.received).hasSize(1)
        assertThat(circuitBreakerRegistry.circuitBreaker("payment-command").record()).isEqualTo(BreakerRecord())
    }
}
