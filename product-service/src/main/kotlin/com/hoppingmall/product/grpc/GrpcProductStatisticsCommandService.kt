package com.hoppingmall.product.grpc

import com.hoppingmall.product.internal.enums.AppliedRequestOperation
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import net.devh.boot.grpc.server.service.GrpcService
import java.math.BigDecimal

@GrpcService
class GrpcProductStatisticsCommandService(
    private val productStatisticsCommandService: ProductStatisticsCommandService,
    private val appliedRequestKeyGuard: AppliedRequestKeyGuard
) : ProductStatisticsCommandServiceGrpcKt.ProductStatisticsCommandServiceCoroutineImplBase() {

    override suspend fun applyRefund(request: ApplyRefundRequest): ApplyRefundResponse {
        require(request.quantity > 0) { "quantity must be positive" }
        val amount = decimalOf("amount", request.amount)
        val productPrice = if (request.hasProductPrice()) decimalOf("product_price", request.productPrice) else null
        val refundAmount = productPrice?.multiply(BigDecimal.valueOf(request.quantity)) ?: amount

        appliedRequestKeyGuard.applyOnce(AppliedRequestOperation.REFUND_STATISTICS, request.requestKey) {
            productStatisticsCommandService.incrementRefundStats(request.productId, request.quantity, refundAmount)
        }
        return ApplyRefundResponse.getDefaultInstance()
    }

    private fun decimalOf(field: String, value: String): BigDecimal =
        requireNotNull(value.toBigDecimalOrNull()) { "$field is not a decimal number" }
}
