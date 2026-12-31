package com.hoppingmall.payment.port

import com.hoppingmall.common.grpc.GrpcRequestAnswerPredicate
import io.grpc.Status
import java.util.function.Predicate

class ProductCommandAnswerPredicate : Predicate<Throwable> {

    private val requestAnswer = GrpcRequestAnswerPredicate()

    override fun test(throwable: Throwable): Boolean =
        requestAnswer.test(throwable) && Status.fromThrowable(throwable).code != Status.Code.ABORTED
}
