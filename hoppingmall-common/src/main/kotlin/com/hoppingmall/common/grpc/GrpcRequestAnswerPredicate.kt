package com.hoppingmall.common.grpc

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.util.function.Predicate

class GrpcRequestAnswerPredicate : Predicate<Throwable> {

    override fun test(throwable: Throwable): Boolean = when (throwable) {
        is StatusRuntimeException -> throwable.status.code in REQUEST_ANSWER_CODES
        is StatusException -> throwable.status.code in REQUEST_ANSWER_CODES
        else -> false
    }

    companion object {
        val REQUEST_ANSWER_CODES: Set<Status.Code> = setOf(
            Status.Code.INVALID_ARGUMENT,
            Status.Code.NOT_FOUND,
            Status.Code.ALREADY_EXISTS,
            Status.Code.PERMISSION_DENIED,
            Status.Code.FAILED_PRECONDITION,
            Status.Code.ABORTED,
            Status.Code.OUT_OF_RANGE,
            Status.Code.UNAUTHENTICATED
        )
    }
}
