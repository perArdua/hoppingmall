package com.hoppingmall.payment.port

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig

@DisplayName("gRPC로 보내는 환불의 주문 닫기 명령이 지키는 약속")
@SpringJUnitConfig(classes = [GrpcOrderCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class GrpcOrderCommandPortContractTest : OrderCommandPortContract() {

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_다시_보내지_않고_서킷은_세지_않는다() {
        callee.willAnswer(CommandKind.CLOSE_ORDER, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        assertFails(PortFailure(FailureKind.REFUSED))

        assertSentAndRecorded(1, BreakerRecord())
    }
}
