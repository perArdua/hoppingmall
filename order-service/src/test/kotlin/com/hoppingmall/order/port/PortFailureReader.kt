package com.hoppingmall.order.port

fun interface PortFailureReader {
    fun read(thrown: Throwable): PortFailure
}

data class PortFailure(val kind: FailureKind, val code: String? = null)

enum class FailureKind { REFUSED, FAILED, UNREACHABLE, NO_CONTENT, NOT_PERMITTED }
