package com.hoppingmall.order.port

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import java.time.Duration

@DisplayName("HTTP로 보내는 재고 명령이 지키는 약속")
@SpringJUnitConfig(classes = [HttpCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class HttpInventoryCommandPortContractTest : InventoryCommandPortContract() {

    @Test
    fun 연결은_2초까지_답은_6초까지만_기다린다() {
        assertThat(connectTimeoutOf(port)).isEqualTo(Duration.ofSeconds(2))
        assertThat(readTimeoutOf(port)).isEqualTo(Duration.ofSeconds(6))
    }

    @Test
    fun 부른_서비스를_믿지_않는다는_답은_다시_보내지_않고_서킷이_실패로_센다() {
        callee.willAnswer(CommandKind.CANCEL, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        val thrown = catchThrowable { port.cancelReservations(listOf("rsv-1")) }

        assertThat(failureReader.read(thrown)).isEqualTo(PortFailure(FailureKind.REFUSED, "A001"))
        assertThat(callee.received).hasSize(1)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(failed = 1))
    }
}
