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
private val START: LocalDateTime = LocalDateTime.of(2026, 1, 1, 0, 0)
private val END: LocalDateTime = LocalDateTime.of(2026, 2, 1, 0, 0)

private fun periodQuestion(): SellerPeriodRequest = SellerPeriodRequest.newBuilder()
    .setSellerUserId(SELLER_USER_ID)
    .setPeriodStart("2026-01-01T00:00:00")
    .setPeriodEnd("2026-02-01T00:00:00")
    .build()

private val COAT = OrderItemInfo(
    id = 5_000_000_012,
    orderId = 6_000_000_022,
    sellerId = SELLER_USER_ID,
    productId = 7_000_000_031,
    productName = "  겨울 외투, 남성용 롱 패딩 (블랙)  ",
    productPrice = BigDecimal("12345678.50"),
    quantity = 70_002,
    totalPrice = BigDecimal("864222186357.00")
)
private val SAME_COAT_IN_SAME_ORDER = COAT.copy(id = 5_000_000_011)
private val FREE_GIFT = OrderItemInfo(
    id = 5_000_000_013,
    orderId = 6_000_000_021,
    sellerId = SELLER_USER_ID,
    productId = 7_000_000_032,
    productName = "사은품",
    productPrice = BigDecimal("0.00"),
    quantity = 1,
    totalPrice = BigDecimal("0.00")
)
private val UNSORTED_ITEMS = listOf(COAT, SAME_COAT_IN_SAME_ORDER, FREE_GIFT, COAT)

private val REFUND = RefundInfo(8_000_000_042, BigDecimal("12345678.50"), BigDecimal("3000.50"))
private val REFUND_OF_SAME_AMOUNT = REFUND.copy(id = 8_000_000_041)
private val ZERO_REFUND = RefundInfo(8_000_000_043, BigDecimal("0.00"), BigDecimal("0.00"))
private val UNSORTED_REFUNDS = listOf(REFUND, REFUND_OF_SAME_AMOUNT, ZERO_REFUND, REFUND)

private fun itemMessage(item: OrderItemInfo): OrderItemResponse = OrderItemResponse.newBuilder()
    .setId(item.id)
    .setOrderId(item.orderId)
    .setSellerId(item.sellerId)
    .setProductId(item.productId)
    .setProductName(item.productName)
    .setProductPrice(item.productPrice.toPlainString())
    .setQuantity(item.quantity)
    .setTotalPrice(item.totalPrice.toPlainString())
    .build()

private fun refundMessage(refund: RefundInfo): CompletedRefundResponse = CompletedRefundResponse.newBuilder()
    .setRefundId(refund.id)
    .setRefundAmount(refund.refundAmount.subtract(refund.returnShippingFee).toPlainString())
    .setReturnShippingFee(refund.returnShippingFee.toPlainString())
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
        OrderItemListResponse.newBuilder().addAllItems(UNSORTED_ITEMS.map(::itemMessage)).build(),
        UNSORTED_ITEMS
    ) {
        override fun ask(context: GrpcSettlementQueryContext) =
            context.orderItems().findDeliveredItemsBySellerAndPeriod(SELLER_USER_ID, START, END)
    },

    REFUNDS(
        "refund-query",
        periodQuestion(),
        CompletedRefundListResponse.newBuilder().addAllRefunds(UNSORTED_REFUNDS.map(::refundMessage)).build(),
        UNSORTED_REFUNDS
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
