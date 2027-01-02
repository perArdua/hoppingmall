package com.hoppingmall.payment.internal

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse.OutcomeCase
import com.hoppingmall.payment.grpc.PaymentCommandServer
import io.grpc.StatusRuntimeException

class GrpcPaymentCommandCaller(private val server: PaymentCommandServer) : PaymentCommandCaller {

    override fun cancelByOrder(orderId: Long): CallerAnswer = try {
        when (server.cancelByOrder(orderId).outcomeCase!!) {
            OutcomeCase.CANCELLED -> CallerAnswer.Cancelled
            OutcomeCase.NO_PAYMENT -> CallerAnswer.NoPayment
            OutcomeCase.PENDING -> CallerAnswer.Refused("PAY013")
            OutcomeCase.NOT_CANCELLABLE -> CallerAnswer.Refused("PAY006")
            OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
        }
    } catch (e: StatusRuntimeException) {
        when (val code = e.trailers?.get(GrpcErrorTrailers.ERROR_CODE)) {
            null, UNEXPECTED_FAILURE -> CallerAnswer.Failed
            else -> CallerAnswer.Refused(code)
        }
    }

    private companion object {
        const val UNEXPECTED_FAILURE = "S001"
    }
}
