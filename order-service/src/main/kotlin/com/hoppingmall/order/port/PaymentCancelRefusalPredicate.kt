package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcRequestAnswerPredicate
import java.util.function.Predicate

class PaymentCancelRefusalPredicate : Predicate<Throwable> {

    private val requestAnswer = GrpcRequestAnswerPredicate()

    override fun test(throwable: Throwable): Boolean = when (throwable) {
        is PaymentCancelPendingException, is PaymentNotCancellableException -> true
        else -> requestAnswer.test(throwable)
    }
}
