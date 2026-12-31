package com.hoppingmall.product.grpc

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component

@Component
class InventoryCommandRejections(meterRegistry: MeterRegistry) {

    private val counters: Map<InventoryCommandRejection, Counter> = InventoryCommandRejection.entries.associateWith {
        Counter.builder("inventory.command.rejected")
            .tag("command", it.command)
            .tag("reason", it.reason)
            .description("Inventory commands received over gRPC that were answered with a rejection value")
            .register(meterRegistry)
    }

    fun record(rejection: InventoryCommandRejection) = counters.getValue(rejection).increment()
}

enum class InventoryCommandRejection(val command: String, val reason: String) {
    RESERVE_SOLD_OUT("reserve", "sold_out"),
    RESERVE_BUSY("reserve", "busy"),
    RESERVE_BUDGET_EXCEEDED("reserve", "budget_exceeded"),
    RESERVE_KEY_CONFLICT("reserve", "key_conflict"),
    CONFIRM_NOT_CONFIRMABLE("confirm", "not_confirmable"),
    CANCEL_BUSY("cancel", "busy"),
    CANCEL_CONFIRMED_BUSY("cancel_confirmed", "busy")
}
