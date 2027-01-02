package com.hoppingmall.order.grpc

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component

@Component
class OrderCommandRejections(meterRegistry: MeterRegistry) {

    private val counters: Map<OrderCommandRejection, Counter> = OrderCommandRejection.entries.associateWith {
        Counter.builder("order.command.rejected")
            .tag("command", it.command)
            .tag("reason", it.reason)
            .description("Order commands received over gRPC that were answered with a rejection value")
            .register(meterRegistry)
    }

    fun record(rejection: OrderCommandRejection) = counters.getValue(rejection).increment()
}

enum class OrderCommandRejection(val command: String, val reason: String) {
    CLOSE_NO_ORDER("close", "no_order"),
    CLOSE_REFUND_INCOMPLETE("close", "refund_incomplete"),
    CLOSE_NOT_CLOSABLE("close", "not_closable")
}
