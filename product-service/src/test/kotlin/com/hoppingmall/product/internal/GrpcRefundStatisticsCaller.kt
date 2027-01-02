package com.hoppingmall.product.internal

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.ApplyRefundRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import com.hoppingmall.product.grpc.ProductStatisticsCommandServiceGrpc
import com.hoppingmall.product.grpc.applyRefundRequest
import io.grpc.StatusRuntimeException

class GrpcRefundStatisticsCaller(private val server: InventoryCommandTestServer) : RefundStatisticsCaller {

    override fun refund(
        productId: Long,
        quantity: Long?,
        amount: String?,
        productPrice: String?,
        requestKey: String?
    ): CallerAnswer {
        val request = applyRefundRequest {
            this.productId = productId
            quantity?.let { this.quantity = it }
            amount?.let { this.amount = it }
            productPrice?.let { this.productPrice = it }
            requestKey?.let { this.requestKey = it }
        }
        return try {
            apply(request)
            CallerAnswer.Done
        } catch (e: StatusRuntimeException) {
            when (val code = e.trailers?.get(GrpcErrorTrailers.ERROR_CODE)) {
                null, UNEXPECTED_FAILURE -> CallerAnswer.Failed
                else -> CallerAnswer.Refused(code)
            }
        }
    }

    fun apply(request: ApplyRefundRequest) {
        ProductStatisticsCommandServiceGrpc.newBlockingStub(server.channel).applyRefund(request)
    }

    private companion object {
        const val UNEXPECTED_FAILURE = "S001"
    }
}
