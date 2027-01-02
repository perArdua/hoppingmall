package com.hoppingmall.common.grpc

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.springframework.scheduling.concurrent.CustomizableThreadFactory
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GrpcHandlerPools(
    declared: List<GrpcHandlerPool>,
    sizeOf: (name: String, defaultSize: Int) -> Int = { _, defaultSize -> defaultSize }
) {
    val executors: Map<String, ThreadPoolExecutor>

    private val dispatchers: Map<String, CoroutineDispatcher>

    private val poolByMethod: Map<String, String>

    private val openCalls: Map<String, AtomicInteger>

    @Volatile
    private var queueTimeRecorder: (pool: String, nanos: Long) -> Unit = { _, _ -> }

    init {
        val duplicateNames = declared.groupBy { it.name }.filterValues { it.size > 1 }.keys
        require(duplicateNames.isEmpty()) { "gRPC handler pools declared twice: $duplicateNames" }
        val methods = declared.flatMap { pool -> pool.methodNames.map { it to pool.name } }
        val duplicateMethods = methods.groupBy { it.first }.filterValues { it.size > 1 }.keys
        require(duplicateMethods.isEmpty()) { "gRPC methods declared in two handler pools: $duplicateMethods" }
        val defaultSizes = mapOf(DEFAULT_POOL to defaultPoolSize()) + declared.associate { it.name to it.defaultSize }
        val sizes = defaultSizes.mapValues { (name, defaultSize) -> sizeOf(name, defaultSize) }
        val invalidSizes = sizes.filterValues { it < 1 }
        require(invalidSizes.isEmpty()) { "gRPC handler pool sizes must be positive: $invalidSizes" }
        poolByMethod = methods.toMap()
        executors = sizes.mapValues { (name, size) -> executor(name, size) }
        openCalls = sizes.mapValues { AtomicInteger() }
        dispatchers = executors.mapValues { (_, executor) -> executor.asCoroutineDispatcher() }
    }

    fun dispatcherOf(fullMethodName: String): CoroutineDispatcher =
        dispatchers.getValue(poolOf(fullMethodName))

    fun handlerCall(fullMethodName: String): HandlerCall {
        val pool = poolOf(fullMethodName)
        return HandlerCall(openCalls.getValue(pool)) { nanos -> queueTimeRecorder(pool, nanos) }
    }

    fun recordQueueTimes(recorder: (pool: String, nanos: Long) -> Unit) {
        queueTimeRecorder = recorder
    }

    fun openCalls(): Map<String, Int> = openCalls.mapValues { it.value.get() }.filterValues { it > 0 }

    fun shutdown() = executors.values.forEach { it.shutdown() }

    private fun poolOf(fullMethodName: String): String = poolByMethod[fullMethodName] ?: DEFAULT_POOL

    private fun executor(name: String, size: Int): ThreadPoolExecutor {
        val threadFactory = CustomizableThreadFactory("$THREAD_NAME_PREFIX$name-").apply { isDaemon = true }
        return ThreadPoolExecutor(size, size, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue(), threadFactory)
            .apply { allowCoreThreadTimeOut(true) }
    }

    class HandlerCall(private val openCalls: AtomicInteger, private val recordQueueTime: (Long) -> Unit) {
        private val state = AtomicReference(State.NOT_STARTED)

        fun start(): Boolean {
            val first = state.compareAndSet(State.NOT_STARTED, State.OPEN)
            if (first) openCalls.incrementAndGet()
            return first
        }

        fun timed(handler: Runnable): Runnable {
            val queuedAt = System.nanoTime()
            return Runnable {
                try {
                    recordQueueTime(System.nanoTime() - queuedAt)
                } finally {
                    handler.run()
                }
            }
        }

        fun finish() {
            if (state.getAndSet(State.FINISHED) == State.OPEN) openCalls.decrementAndGet()
        }

        private enum class State { NOT_STARTED, OPEN, FINISHED }
    }

    companion object {
        const val DEFAULT_POOL = "default"
        const val THREAD_NAME_PREFIX = "grpc-handler-"
        const val IDLE_SECONDS = 60L
        private const val MIN_DEFAULT_POOL_SIZE = 16

        fun defaultPoolSize(processors: Int = Runtime.getRuntime().availableProcessors()): Int =
            maxOf(MIN_DEFAULT_POOL_SIZE, processors)
    }
}
