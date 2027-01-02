package com.hoppingmall.payment.port

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig

@DisplayName("gRPC로 보내는 환불의 재고 증가와 통계 명령이 지키는 약속")
@SpringJUnitConfig(classes = [GrpcProductCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class GrpcProductCommandPortContractTest : ProductCommandPortContract() {

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 부른_서비스를_믿지_않는다는_답은_다시_보내지_않고_서킷은_세지_않는다(command: Command) {
        callee.willAnswer(command.kind, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        assertFails(command, PortFailure(FailureKind.REFUSED))

        assertSentAndRecorded(command, 1, BreakerRecord())
    }
}
