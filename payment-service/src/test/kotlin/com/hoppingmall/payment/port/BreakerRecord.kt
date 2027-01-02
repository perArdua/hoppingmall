package com.hoppingmall.payment.port

import io.github.resilience4j.circuitbreaker.CircuitBreaker

data class BreakerRecord(val succeeded: Int = 0, val failed: Int = 0, val slow: Int = 0)

fun CircuitBreaker.record(): BreakerRecord =
    BreakerRecord(metrics.numberOfSuccessfulCalls, metrics.numberOfFailedCalls, metrics.numberOfSlowCalls)
