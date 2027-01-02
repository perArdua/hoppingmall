package com.hoppingmall.common.resilience

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

object SimultaneousCalls {

    private const val THREADS = 16
    private const val ROUNDS = 20
    private const val CALLS_PER_ROUND = 200

    fun outcomes(adapter: Class<*>, call: () -> Any?): Map<String, Int> = withoutLogsOf(adapter) {
        val start = CyclicBarrier(THREADS)
        val rounds = Callable {
            List(ROUNDS) {
                start.await()
                List(CALLS_PER_ROUND) { runCatching(call).fold({ it.toString() }, { it.javaClass.simpleName }) }
            }.flatten()
        }
        Executors.newFixedThreadPool(THREADS).use { pool ->
            List(THREADS) { pool.submit(rounds) }.flatMap { it.get() }.groupingBy { it }.eachCount()
        }
    }

    private fun <T> withoutLogsOf(adapter: Class<*>, block: () -> T): T {
        val logger = LoggerFactory.getLogger(adapter) as Logger
        val level = logger.level
        logger.level = Level.OFF
        return try {
            block()
        } finally {
            logger.level = level
        }
    }
}
