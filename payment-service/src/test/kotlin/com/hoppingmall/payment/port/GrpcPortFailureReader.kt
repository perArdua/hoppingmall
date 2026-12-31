package com.hoppingmall.payment.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.io.IOException

object GrpcPortFailureReader : PortFailureReader {

    private val NO_ANSWER = setOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)
    private val FAILURE_CODES = setOf("S001", "UNAVAILABLE")

    override fun read(thrown: Throwable): PortFailure = when (thrown) {
        is CallNotPermittedException -> PortFailure(FailureKind.NOT_PERMITTED)
        is OrderToCloseNotFoundException -> PortFailure(FailureKind.REFUSED, Refusal.ORDER_NOT_FOUND.code)
        is OrderRefundIncompleteException -> PortFailure(FailureKind.REFUSED, Refusal.REFUND_NOT_COMPLETED.code)
        is OrderNotClosableException -> PortFailure(FailureKind.REFUSED, Refusal.ORDER_NOT_CLOSABLE.code)
        is StatusRuntimeException -> read(thrown)
        else -> throw AssertionError("알 수 없는 실패", thrown)
    }

    private fun read(answer: StatusRuntimeException): PortFailure {
        val errorCode = answer.trailers?.get(GrpcErrorTrailers.ERROR_CODE)
        return when {
            answer.status.code in NO_ANSWER || answer.cause is IOException -> PortFailure(FailureKind.UNREACHABLE)
            errorCode in FAILURE_CODES -> PortFailure(FailureKind.FAILED)
            else -> PortFailure(FailureKind.REFUSED, errorCode)
        }
    }
}
