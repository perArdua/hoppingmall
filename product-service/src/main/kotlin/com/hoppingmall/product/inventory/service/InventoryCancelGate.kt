package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.exception.InventoryBusyException
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Component
class InventoryCancelGate(
    meterRegistry: MeterRegistry,
    @Value("\${inventory.cancel.permits:4}") permits: Int,
    @Value("\${inventory.cancel.wait-ms:2000}") private val waitMs: Long,
    @Value("\${inventory.cancel.max-waiting:100}") private val maxWaiting: Int
) {
    private val semaphore = Semaphore(permits, true)

    private val waiting = AtomicInteger()

    private val waitCounter = Counter.builder("inventory.cancel.wait")
        .description("Cancels that waited for a permit before opening a transaction")
        .register(meterRegistry)

    private val queueFullCounter = Counter.builder("inventory.cancel.rejected")
        .tag("reason", "queue_full")
        .register(meterRegistry)

    private val timeoutCounter = Counter.builder("inventory.cancel.rejected")
        .tag("reason", "wait_timeout")
        .register(meterRegistry)

    init {
        require(permits > 0) { "inventory.cancel.permits must be positive" }
        require(waitMs > 0) { "inventory.cancel.wait-ms must be positive" }
        require(maxWaiting > 0) { "inventory.cancel.max-waiting must be positive" }
    }

    fun <T> withPermit(block: () -> T): T {
        if (!semaphore.tryAcquire(0, TimeUnit.MILLISECONDS)) awaitPermit()
        try {
            return block()
        } finally {
            semaphore.release()
        }
    }

    private fun awaitPermit() {
        try {
            if (waiting.incrementAndGet() > maxWaiting) {
                queueFullCounter.increment()
                throw InventoryBusyException()
            }
            waitCounter.increment()
            if (!semaphore.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) {
                timeoutCounter.increment()
                throw InventoryBusyException()
            }
        } finally {
            waiting.decrementAndGet()
        }
    }
}
