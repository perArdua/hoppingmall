package com.hoppingmall.payment.grpc

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component

@Component
class PaymentCommandRejections(meterRegistry: MeterRegistry) {

    private val counters: Map<PaymentCommandRejection, Counter> = PaymentCommandRejection.entries.associateWith {
        Counter.builder("payment.command.rejected")
            .tag("command", it.command)
            .tag("reason", it.reason)
            .description("Payment commands received over gRPC that were answered with a rejection value")
            .register(meterRegistry)
    }

    fun record(rejection: PaymentCommandRejection) = counters.getValue(rejection).increment()
}

enum class PaymentCommandRejection(val command: String, val reason: String) {
    CANCEL_NO_PAYMENT("cancel", "no_payment"),
    CANCEL_PENDING("cancel", "pending"),
    CANCEL_NOT_CANCELLABLE("cancel", "not_cancellable")
}
