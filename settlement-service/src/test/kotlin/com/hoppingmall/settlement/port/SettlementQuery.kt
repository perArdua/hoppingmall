package com.hoppingmall.settlement.port

import com.google.protobuf.MessageLite
import com.hoppingmall.order.grpc.CompletedRefundListResponse
import com.hoppingmall.order.grpc.CompletedRefundResponse
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.user.grpc.SellerResponse
import java.math.BigDecimal
import java.time.LocalDateTime

enum class SettlementQuery(val circuitBreaker: String, private val message: MessageLite, val answer: Any) {

    ORDER_ITEMS(
        "order-item-query",
        OrderItemListResponse.newBuilder().addItems(
            OrderItemResponse.newBuilder().setId(11).setOrderId(21).setSellerId(3).setProductId(31)
                .setProductName("겨울 외투").setProductPrice("12000.50").setQuantity(2).setTotalPrice("24001.00")
        ).build(),
        listOf(OrderItemInfo(11, 21, 3, 31, "겨울 외투", BigDecimal("12000.50"), 2, BigDecimal("24001.00")))
    ) {
        override fun ask(context: GrpcSettlementQueryContext) =
            context.orderItems().findDeliveredItemsBySellerAndPeriod(3, START, END)
    },

    REFUNDS(
        "refund-query",
        CompletedRefundListResponse.newBuilder().addRefunds(
            CompletedRefundResponse.newBuilder().setRefundId(41).setRefundAmount("5000.50")
        ).build(),
        listOf(RefundInfo(41, BigDecimal("5000.50")))
    ) {
        override fun ask(context: GrpcSettlementQueryContext) =
            context.refunds().findCompletedBySellerAndPeriod(3, START, END)
    },

    SELLER(
        "seller-query",
        SellerResponse.newBuilder().setId(5).setUserId(10).setApprovalStatus("APPROVED").build(),
        SellerInfo(id = 5, userId = 10, approved = true)
    ) {
        override fun ask(context: GrpcSettlementQueryContext) = context.sellers().findByUserId(10)
    };

    val bytes: ByteArray
        get() = message.toByteArray()

    abstract fun ask(context: GrpcSettlementQueryContext): Any?

    private companion object {
        val START: LocalDateTime = LocalDateTime.of(2026, 1, 1, 0, 0)
        val END: LocalDateTime = LocalDateTime.of(2026, 2, 1, 0, 0)
    }
}
