package com.hoppingmall.order.port

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import java.time.Duration

@DisplayName("예약은 gRPC로, 나머지는 어댑터를 거쳐 아직 HTTP로 보내는 재고 명령이 지키는 약속")
@SpringJUnitConfig(classes = [GrpcCommandTransport::class], initializers = [ConfigDataApplicationContextInitializer::class])
class GrpcInventoryCommandPortContractTest : InventoryCommandPortContract() {

    @Autowired
    private lateinit var httpAdapter: HttpInventoryCommandAdapter

    @Test
    fun HTTP로_보내는_명령은_연결은_2초까지_답은_6초까지만_기다린다() {
        assertThat(connectTimeoutOf(httpAdapter)).isEqualTo(Duration.ofSeconds(2))
        assertThat(readTimeoutOf(httpAdapter)).isEqualTo(Duration.ofSeconds(6))
    }

    @Test
    fun HTTP로_보낸_명령에_부른_서비스를_믿지_않는다는_답이_오면_다시_보내지_않고_서킷이_실패로_센다() {
        callee.willAnswer(CommandKind.CANCEL, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        val thrown = catchThrowable { port.cancelReservations(listOf("rsv-1")) }

        assertThat(failureReader.read(thrown)).isEqualTo(PortFailure(FailureKind.REFUSED, "A001"))
        assertThat(callee.received).hasSize(1)
        assertThat(breaker.record()).isEqualTo(BreakerRecord(failed = 1))
    }

    @Test
    fun gRPC로_보낸_예약에_부른_서비스를_믿지_않는다는_답이_오면_다시_보내지_않고_서킷은_세지_않는다() {
        callee.willAnswer(CommandKind.RESERVE, CalleeOutcome.Refused(Refusal.CALLER_NOT_TRUSTED))

        val thrown = catchThrowable { port.batchReserveStock(listOf(100L to 2)) }

        assertThat(failureReader.read(thrown)).isEqualTo(PortFailure(FailureKind.REFUSED))
        assertThat(callee.received).hasSize(1)
        assertThat(breaker.record()).isEqualTo(BreakerRecord())
    }
}
