package com.hoppingmall.order.internal

import com.hoppingmall.order.grpc.CompletedRefundListResponse
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderSummaryResponse
import com.hoppingmall.order.grpc.TerminalCheckResponse
import java.math.BigDecimal

fun OrderSummaryResponse.asHttpDto() = InternalOrderController.OrderSummaryResponse(
    orderId = orderId,
    buyerId = buyerId,
    totalAmount = BigDecimal(totalAmount),
    status = status
)

fun TerminalCheckResponse.asHttpDto() = InternalOrderController.TerminalCheckResponse(
    terminalReservationIds = terminalReservationIdsList.toList(),
    cancelledReservationIds = cancelledReservationIdsList.toList()
)

fun OrderItemListResponse.asHttpDtos() = itemsList.map { item ->
    InternalOrderController.OrderItemResponse(
        id = item.id,
        orderId = item.orderId,
        sellerId = item.sellerId,
        productId = item.productId,
        productName = item.productName,
        productPrice = BigDecimal(item.productPrice),
        quantity = item.quantity,
        totalPrice = BigDecimal(item.totalPrice),
        buyerId = item.buyerId.takeIf { it != 0L }
    )
}

fun CompletedRefundListResponse.asHttpDtos() = refundsList.map { refund ->
    InternalOrderController.RefundResponse(id = refund.refundId, refundAmount = BigDecimal(refund.refundAmount))
}
