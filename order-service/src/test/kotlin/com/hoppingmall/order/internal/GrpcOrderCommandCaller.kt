package com.hoppingmall.order.internal

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.order.grpc.CloseOrderResponse.OutcomeCase
import com.hoppingmall.order.grpc.OrderCommandServer
import io.grpc.Status
import io.grpc.StatusRuntimeException

class GrpcOrderCommandCaller(private val server: OrderCommandServer) : OrderCommandCaller {

    override fun close(orderId: Long, trusted: Boolean): CallerAnswer = try {
        val answer = if (trusted) server.close(orderId) else server.close(orderId, token = null)
        when (answer.outcomeCase!!) {
            OutcomeCase.CLOSED -> CallerAnswer.Closed
            OutcomeCase.NO_ORDER -> CallerAnswer.NoOrder
            OutcomeCase.REFUND_INCOMPLETE -> CallerAnswer.Refused("RFD014")
            OutcomeCase.NOT_CLOSABLE -> CallerAnswer.Refused("ORD003")
            OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
        }
    } catch (e: StatusRuntimeException) {
        val code = e.trailers?.get(GrpcErrorTrailers.ERROR_CODE)
        when {
            e.status.code == Status.Code.UNAUTHENTICATED -> CallerAnswer.NotTrusted
            code == null || code == UNEXPECTED_FAILURE -> CallerAnswer.Failed
            else -> CallerAnswer.Refused(code)
        }
    }

    private companion object {
        const val UNEXPECTED_FAILURE = "S001"
    }
}
