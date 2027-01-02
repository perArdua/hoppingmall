package com.hoppingmall.settlement.port

import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName

@DisplayName("애플리케이션이 만든 gRPC 채널로 묻는 배송 완료 주문 항목 조회가 지키는 약속")
class GrpcOrderItemQueryPortContractTest : OrderItemQueryPortContract() {

    override val port: OrderItemQueryPort
        get() = context.orderItems()

    override val callee: GrpcQueryCallee
        get() = context.callee

    override val circuitBreakerRegistry: CircuitBreakerRegistry
        get() = context.circuitBreakerRegistry

    override fun calleeAnswers(items: List<OrderItemInfo>) = answersMessages(items.map(::message))

    override fun calleeAnswersWithAmountsInSecondItem(productPrice: String?, totalPrice: String?) {
        val second = message(ITEMS[1]).toBuilder().clearProductPrice().clearTotalPrice()
        productPrice?.let(second::setProductPrice)
        totalPrice?.let(second::setTotalPrice)
        answersMessages(listOf(message(ITEMS[0]), second.build()))
    }

    override fun questionsAsked(): List<PeriodQuestion> = context.periodQuestionsAsked("FindDeliveredItemsBySellerAndPeriod")

    private fun answersMessages(items: List<OrderItemResponse>) =
        callee.answers(OrderItemListResponse.newBuilder().addAllItems(items).build().toByteArray())

    private fun message(item: OrderItemInfo): OrderItemResponse = OrderItemResponse.newBuilder()
        .setId(item.id)
        .setOrderId(item.orderId)
        .setSellerId(item.sellerId)
        .setProductId(item.productId)
        .setProductName(item.productName)
        .setProductPrice(item.productPrice.toPlainString())
        .setQuantity(item.quantity)
        .setTotalPrice(item.totalPrice.toPlainString())
        .build()

    companion object {
        private lateinit var context: GrpcSettlementQueryContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            context = GrpcSettlementQueryContext()
        }

        @JvmStatic
        @AfterAll
        fun stopContext() {
            context.close()
        }
    }
}
