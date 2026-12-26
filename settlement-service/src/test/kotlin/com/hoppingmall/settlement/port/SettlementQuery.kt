package com.hoppingmall.settlement.port

import com.google.protobuf.MessageLite
import com.hoppingmall.order.grpc.CompletedRefundListResponse
import com.hoppingmall.order.grpc.CompletedRefundResponse
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.SellerPeriodRequest
import com.hoppingmall.user.grpc.SellerByUserIdRequest
import com.hoppingmall.user.grpc.SellerResponse
import java.math.BigDecimal
import java.time.LocalDateTime

private const val SELLER_USER_ID = 4_000_000_003
private const val PRODUCT_NAME = "  겨울 외투, 남성용 롱 패딩 (블랙)  "
private val START: LocalDateTime = LocalDateTime.of(2026, 1, 1, 0, 0)
private val END: LocalDateTime = LocalDateTime.of(2026, 2, 1, 0, 0)

private fun periodQuestion(): SellerPeriodRequest = SellerPeriodRequest.newBuilder()
    .setSellerUserId(SELLER_USER_ID)
    .setPeriodStart("2026-01-01T00:00:00")
    .setPeriodEnd("2026-02-01T00:00:00")
    .build()

enum class SettlementQuery(
    val circuitBreaker: String,
    val question: MessageLite,
    private val message: MessageLite,
    val answer: Any
) {

    ORDER_ITEMS(
        "order-item-query",
        periodQuestion(),
        OrderItemListResponse.newBuilder().addItems(
            OrderItemResponse.newBuilder()
                .setId(5_000_000_011)
                .setOrderId(6_000_000_021)
                .setSellerId(SELLER_USER_ID)
                .setProductId(7_000_000_031)
                .setProductName(PRODUCT_NAME)
                .setProductPrice("12345678.50")
                .setQuantity(70_002)
                .setTotalPrice("864222185357.00")
        ).build(),
        listOf(
            OrderItemInfo(
                id = 5_000_000_011,
                orderId = 6_000_000_021,
                sellerId = SELLER_USER_ID,
                productId = 7_000_000_031,
                productName = PRODUCT_NAME,
                productPrice = BigDecimal("12345678.50"),
                quantity = 70_002,
                totalPrice = BigDecimal("864222185357.00")
            )
        )
    ) {
        override fun ask(context: GrpcSettlementQueryContext) =
            context.orderItems().findDeliveredItemsBySellerAndPeriod(SELLER_USER_ID, START, END)
    },

    REFUNDS(
        "refund-query",
        periodQuestion(),
        CompletedRefundListResponse.newBuilder().addRefunds(
            CompletedRefundResponse.newBuilder().setRefundId(8_000_000_041).setRefundAmount("12345678.50")
        ).build(),
        listOf(RefundInfo(8_000_000_041, BigDecimal("12345678.50")))
    ) {
        override fun ask(context: GrpcSettlementQueryContext) =
            context.refunds().findCompletedBySellerAndPeriod(SELLER_USER_ID, START, END)
    },

    SELLER(
        "seller-query",
        SellerByUserIdRequest.newBuilder().setUserId(SELLER_USER_ID).build(),
        SellerResponse.newBuilder()
            .setId(9_000_000_005)
            .setUserId(SELLER_USER_ID)
            .setBusinessNumber("123-45-67890")
            .setApprovalStatus("APPROVED")
            .build(),
        SellerInfo(id = 9_000_000_005, userId = SELLER_USER_ID, approved = true)
    ) {
        override fun ask(context: GrpcSettlementQueryContext) = context.sellers().findByUserId(SELLER_USER_ID)
    };

    val bytes: ByteArray
        get() = message.toByteArray()

    abstract fun ask(context: GrpcSettlementQueryContext): Any?
}
