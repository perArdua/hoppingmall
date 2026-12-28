package com.hoppingmall.payment.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import java.time.Duration

@DisplayName("HTTP로 보내는 환불의 재고 증가와 통계 명령이 지키는 약속")
@SpringJUnitConfig(classes = [HttpProductCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class HttpProductCommandPortContractTest : ProductCommandPortContract() {

    @Test
    fun 연결은_2초까지_답은_5초까지만_기다린다() {
        assertThat(listOf(inventoryPort, statisticsPort).map { connectTimeoutOf(it) }).containsOnly(Duration.ofSeconds(2))
        assertThat(listOf(inventoryPort, statisticsPort).map { readTimeoutOf(it) }).containsOnly(Duration.ofSeconds(5))
    }

    @ParameterizedTest
    @EnumSource(Command::class)
    fun 부른_서비스를_믿지_않는다는_답은_다시_보내지_않고_서킷이_실패로_센다(command: Command) {
        callee.willAnswer(command.kind, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        assertFails(command, PortFailure(FailureKind.REFUSED, "A001"))

        assertSentAndRecorded(command, 1, BreakerRecord(failed = 1))
    }
}
