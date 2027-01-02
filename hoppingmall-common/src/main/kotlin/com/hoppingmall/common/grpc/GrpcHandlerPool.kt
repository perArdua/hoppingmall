package com.hoppingmall.common.grpc

import io.grpc.MethodDescriptor

class GrpcHandlerPool(
    val name: String,
    val defaultSize: Int,
    vararg methods: MethodDescriptor<*, *>
) {
    val methodNames: Set<String> = methods.map { it.fullMethodName }.toSet()

    init {
        require(name.matches(NAME_PATTERN)) { "gRPC handler pool name must match $NAME_PATTERN: $name" }
        require(name != GrpcHandlerPools.DEFAULT_POOL) { "gRPC handler pool name is reserved: $name" }
        require(methodNames.isNotEmpty()) { "gRPC handler pool has no method: $name" }
    }

    private companion object {
        val NAME_PATTERN = Regex("[a-z]+(-[a-z]+)*")
    }
}
