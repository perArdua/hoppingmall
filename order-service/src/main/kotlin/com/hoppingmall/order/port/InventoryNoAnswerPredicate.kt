package com.hoppingmall.order.port

import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.util.function.Predicate

class InventoryNoAnswerPredicate : Predicate<Throwable> {

    override fun test(throwable: Throwable): Boolean =
        throwable is StatusRuntimeException && throwable.status.code in NO_ANSWER

    companion object {
        private val NO_ANSWER = setOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)
    }
}
