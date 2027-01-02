package com.hoppingmall.common.grpc

import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationListener
import org.springframework.context.SmartLifecycle
import org.springframework.context.event.ContextClosedEvent
import java.time.Duration

class GrpcHandlerDrain(
    private val pools: GrpcHandlerPools,
    private val gracePeriod: Duration,
    private val context: ApplicationContext
) : SmartLifecycle, ApplicationListener<ContextClosedEvent> {

    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var running = false

    @Volatile
    private var closingSince: Long? = null

    override fun onApplicationEvent(event: ContextClosedEvent) {
        if (event.applicationContext === context) closingSince = System.nanoTime()
    }

    override fun start() {
        running = true
    }

    override fun stop() {
        running = false
        val since = closingSince ?: System.nanoTime()
        while (pools.openCalls().isNotEmpty() && System.nanoTime() - since < gracePeriod.toNanos()) {
            Thread.sleep(CHECK_INTERVAL_MILLIS)
        }
        pools.openCalls().forEach { (pool, open) ->
            val waiting = minOf(open, pools.executors.getValue(pool).queue.size)
            log.warn(
                "GrpcHandlersStillRunning: pool={}, running={}, waiting={}, gracePeriod={}",
                pool, open - waiting, waiting, gracePeriod
            )
        }
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = PHASE

    companion object {
        const val PHASE = Int.MAX_VALUE - 1
        private const val CHECK_INTERVAL_MILLIS = 20L
    }
}
