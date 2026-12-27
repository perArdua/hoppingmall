package com.hoppingmall.common.grpc

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.springframework.scheduling.concurrent.CustomizableThreadFactory
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class GrpcHandlerPools(
    declared: List<GrpcHandlerPool>,
    sizeOf: (name: String, defaultSize: Int) -> Int = { _, defaultSize -> defaultSize }
) {
    val executors: Map<String, ThreadPoolExecutor>

    private val dispatchers: Map<String, CoroutineDispatcher>

    private val poolByMethod: Map<String, String>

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
        dispatchers = executors.mapValues { (_, executor) -> executor.asCoroutineDispatcher() }
    }

    fun dispatcherOf(fullMethodName: String): CoroutineDispatcher =
        dispatchers.getValue(poolByMethod[fullMethodName] ?: DEFAULT_POOL)

    fun shutdown() = executors.values.forEach { it.shutdown() }

    private fun executor(name: String, size: Int): ThreadPoolExecutor {
        val threadFactory = CustomizableThreadFactory("$THREAD_NAME_PREFIX$name-").apply { isDaemon = true }
        return ThreadPoolExecutor(size, size, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue(), threadFactory)
            .apply { allowCoreThreadTimeOut(true) }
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
