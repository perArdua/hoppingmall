package com.hoppingmall.payment.port

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import java.time.Duration

@DisplayName("HTTP로 보내는 환불의 주문 닫기 명령이 지키는 약속")
@SpringJUnitConfig(classes = [HttpOrderCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class HttpOrderCommandPortContractTest : OrderCommandPortContract() {

    @Test
    fun 연결은_2초까지_답은_5초까지만_기다린다() {
        assertThat(connectTimeoutOf(port)).isEqualTo(Duration.ofSeconds(2))
        assertThat(readTimeoutOf(port)).isEqualTo(Duration.ofSeconds(5))
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_다시_보내지_않고_서킷이_실패로_센다() {
        callee.willAnswer(CommandKind.CLOSE_ORDER, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        assertFails(PortFailure(FailureKind.REFUSED, "A001"))

        assertSentAndRecorded(1, BreakerRecord(failed = 1))
    }
}
