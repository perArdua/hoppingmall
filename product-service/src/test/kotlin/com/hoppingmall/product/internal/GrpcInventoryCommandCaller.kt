package com.hoppingmall.product.internal

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.BatchReserveStockResponse.OutcomeCase
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import io.grpc.StatusRuntimeException
import java.time.Duration

class GrpcInventoryCommandCaller(
    private val server: InventoryCommandTestServer,
    private val commandsNotMovedYet: InventoryCommandCaller
) : InventoryCommandCaller by commandsNotMovedYet {

    override fun reserve(items: List<Pair<Long, Int>>, requestKey: String?, budget: Duration?): CallerAnswer = try {
        val request = InventoryCommandTestServer.reserveRequest(requestKey.orEmpty(), *items.toTypedArray())
        answerOf(server.stub(deadline = budget?.plus(RESPONSE_MARGIN)).batchReserveStock(request))
    } catch (e: StatusRuntimeException) {
        when (val code = e.trailers?.get(GrpcErrorTrailers.ERROR_CODE)) {
            null, UNEXPECTED_FAILURE -> CallerAnswer.Failed
            else -> CallerAnswer.Refused(code)
        }
    }

    private fun answerOf(response: BatchReserveStockResponse): CallerAnswer = when (response.outcomeCase!!) {
        OutcomeCase.RESERVED ->
            CallerAnswer.Reserved(response.reserved.reservationsList.associate { it.productId to it.reservationId })
        OutcomeCase.SOLD_OUT -> CallerAnswer.Refused("INV002")
        OutcomeCase.BUSY -> CallerAnswer.Refused("INV005")
        OutcomeCase.BUDGET_EXCEEDED -> CallerAnswer.Refused("INV006")
        OutcomeCase.KEY_CONFLICT -> CallerAnswer.Refused("INV009")
        OutcomeCase.OUTCOME_NOT_SET -> CallerAnswer.Failed
    }

    private companion object {
        const val UNEXPECTED_FAILURE = "S001"
        val RESPONSE_MARGIN: Duration = Duration.ofSeconds(1)
    }
}
