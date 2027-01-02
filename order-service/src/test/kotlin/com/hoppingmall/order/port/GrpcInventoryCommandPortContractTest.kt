package com.hoppingmall.order.port

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig

@DisplayName("gRPC로 보내는 재고 명령이 지키는 약속")
@SpringJUnitConfig(classes = [GrpcCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class GrpcInventoryCommandPortContractTest : InventoryCommandPortContract() {

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 부른_서비스를_믿지_않는다는_답이_오면_다시_보내지_않고_서킷은_세지_않는다(command: Command) {
        callee.willAnswer(command.kind, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        val thrown = catchThrowable { send(command) }

        assertThat(failureReader.read(thrown)).isEqualTo(PortFailure(FailureKind.REFUSED))
        assertThat(callee.received).hasSize(1)
        assertThat(breaker.record()).isEqualTo(BreakerRecord())
    }
}
