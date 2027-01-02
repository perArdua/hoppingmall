package com.hoppingmall.product.internal

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsResponse
import com.hoppingmall.product.grpc.BatchCancelReservationsResponse
import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import io.grpc.StatusRuntimeException
import java.time.Duration

class GrpcInventoryCommandCaller(private val server: InventoryCommandTestServer) : InventoryCommandCaller {

    override fun reserve(items: List<Pair<Long, Int>>, requestKey: String?, budget: Duration?): CallerAnswer = answered {
        val request = InventoryCommandTestServer.reserveRequest(requestKey.orEmpty(), *items.toTypedArray())
        val answer = server.stub(deadline = budget?.plus(RESPONSE_MARGIN)).batchReserveStock(request)
        when (answer.outcomeCase!!) {
            BatchReserveStockResponse.OutcomeCase.RESERVED ->
                CallerAnswer.Reserved(answer.reserved.reservationsList.associate { it.productId to it.reservationId })
            BatchReserveStockResponse.OutcomeCase.SOLD_OUT -> CallerAnswer.Refused("INV002")
            BatchReserveStockResponse.OutcomeCase.BUSY -> CallerAnswer.Refused("INV005")
            BatchReserveStockResponse.OutcomeCase.BUDGET_EXCEEDED -> CallerAnswer.Refused("INV006")
            BatchReserveStockResponse.OutcomeCase.KEY_CONFLICT -> CallerAnswer.Refused("INV009")
            BatchReserveStockResponse.OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
        }
    }

    override fun confirm(reservationIds: List<String>): CallerAnswer = answered {
        val request = InventoryCommandTestServer.confirmRequest(*reservationIds.toTypedArray())
        when (server.stub().batchConfirmReservations(request).outcomeCase!!) {
            BatchConfirmReservationsResponse.OutcomeCase.CONFIRMED -> CallerAnswer.Confirmed(true)
            BatchConfirmReservationsResponse.OutcomeCase.NOT_CONFIRMABLE -> CallerAnswer.Confirmed(false)
            BatchConfirmReservationsResponse.OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
        }
    }

    override fun cancel(reservationIds: List<String>): CallerAnswer = answered {
        val request = InventoryCommandTestServer.cancelRequest(*reservationIds.toTypedArray())
        when (server.stub().batchCancelReservations(request).outcomeCase!!) {
            BatchCancelReservationsResponse.OutcomeCase.DONE -> CallerAnswer.Done
            BatchCancelReservationsResponse.OutcomeCase.BUSY -> CallerAnswer.Refused("INV005")
            BatchCancelReservationsResponse.OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
        }
    }

    override fun cancelConfirmed(reservationIds: List<String>): CallerAnswer = answered {
        val request = InventoryCommandTestServer.cancelConfirmedRequest(*reservationIds.toTypedArray())
        when (server.stub().batchCancelConfirmedReservations(request).outcomeCase!!) {
            BatchCancelConfirmedReservationsResponse.OutcomeCase.DONE -> CallerAnswer.Done
            BatchCancelConfirmedReservationsResponse.OutcomeCase.BUSY -> CallerAnswer.Refused("INV005")
            BatchCancelConfirmedReservationsResponse.OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
        }
    }

    override fun increase(productId: Long, quantity: Int, requestKey: String?): CallerAnswer = answered {
        server.stub().increaseStock(InventoryCommandTestServer.increaseRequest(productId, quantity, requestKey.orEmpty()))
        CallerAnswer.Done
    }

    private fun answered(call: () -> CallerAnswer): CallerAnswer = try {
        call()
    } catch (e: StatusRuntimeException) {
        when (val code = e.trailers?.get(GrpcErrorTrailers.ERROR_CODE)) {
            null, UNEXPECTED_FAILURE -> CallerAnswer.Failed
            else -> CallerAnswer.Refused(code)
        }
    }

    private companion object {
        const val UNEXPECTED_FAILURE = "S001"
        val RESPONSE_MARGIN: Duration = Duration.ofSeconds(1)
    }
}
