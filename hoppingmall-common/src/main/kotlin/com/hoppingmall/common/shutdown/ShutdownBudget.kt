package com.hoppingmall.common.shutdown

import java.time.Duration

object ShutdownBudget {

    val PRE_STOP: Duration = Duration.ofSeconds(5)
    val GRPC_CALLS: Duration = Duration.ofSeconds(10)
    val OTHER_PHASE: Duration = Duration.ofSeconds(2)
    val KAFKA_LISTENERS: Duration = Duration.ofSeconds(5)
    val WEB_REQUESTS: Duration = Duration.ofSeconds(10)
    val WEB_SERVER_STOP: Duration = Duration.ofSeconds(7)
    val BACKGROUND_TASKS: Duration = Duration.ofSeconds(5)

    const val BUSY_PRODUCERS = 3
    val PRODUCER_CLOSE: Duration = Duration.ofSeconds(3)
    val GRPC_CHANNELS: Duration = Duration.ofSeconds(2)
    val TRACE_FLUSH: Duration = Duration.ofSeconds(10)
    val BEAN_CLOSE: Duration = PRODUCER_CLOSE.multipliedBy(BUSY_PRODUCERS.toLong()) + GRPC_CHANNELS + TRACE_FLUSH

    val TOTAL: Duration = listOf(
        PRE_STOP,
        GRPC_CALLS,
        OTHER_PHASE,
        KAFKA_LISTENERS,
        WEB_REQUESTS,
        WEB_SERVER_STOP,
        BACKGROUND_TASKS,
        BEAN_CLOSE
    ).reduce(Duration::plus)
}
