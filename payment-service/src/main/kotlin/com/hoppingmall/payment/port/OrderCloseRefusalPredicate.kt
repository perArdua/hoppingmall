package com.hoppingmall.payment.port

import com.hoppingmall.common.grpc.GrpcRequestAnswerPredicate
import java.util.function.Predicate

class OrderCloseRefusalPredicate : Predicate<Throwable> {

    private val requestAnswer = GrpcRequestAnswerPredicate()

    override fun test(throwable: Throwable): Boolean =
        throwable is OrderCloseRefusedException || requestAnswer.test(throwable)
}
