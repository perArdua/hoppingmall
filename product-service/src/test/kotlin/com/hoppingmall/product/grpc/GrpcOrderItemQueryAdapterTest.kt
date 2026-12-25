package com.hoppingmall.product.grpc

import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.product.statistics.port.OrderItemInfo
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@DisplayName("GrpcOrderItemQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcOrderItemQueryAdapterTest {

    private val service = FakeOrderQueryService()
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name).addService(service).build().start()
        channel = InProcessChannelBuilder.forName(name).build()
    }

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
        server.shutdownNow()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun 주문별_상품_목록_조회는_주문_id를_보내고_항목마다_값을_옮긴다() {
        service.items = listOf(
            item(id = 1L, productId = 100L, quantity = 2, totalPrice = "20000.00"),
            item(id = 2L, productId = 200L, quantity = 1, totalPrice = "15000.00")
        )

        val result = adapter().findByOrderId(ORDER_ID)

        assertThat(service.requestedOrderIds).containsExactly(ORDER_ID)
        assertThat(result).containsExactly(
            OrderItemInfo(id = 1L, orderId = ORDER_ID, productId = 100L, quantity = 2, totalPrice = BigDecimal("20000.00")),
            OrderItemInfo(id = 2L, orderId = ORDER_ID, productId = 200L, quantity = 1, totalPrice = BigDecimal("15000.00"))
        )
    }

    @Test
    fun 주문별_상품_목록_응답이_비어_있으면_빈_목록을_돌려준다() {
        service.items = emptyList()

        val result = adapter().findByOrderId(ORDER_ID)

        assertThat(result).isEmpty()
    }

    private fun adapter() = GrpcOrderItemQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))

    private fun item(id: Long, productId: Long, quantity: Int, totalPrice: String): OrderItemResponse =
        OrderItemResponse.newBuilder()
            .setId(id)
            .setOrderId(ORDER_ID)
            .setSellerId(3L)
            .setProductId(productId)
            .setProductName("상품$productId")
            .setProductPrice("10000.00")
            .setQuantity(quantity)
            .setTotalPrice(totalPrice)
            .build()

    private class FakeOrderQueryService : OrderQueryServiceGrpc.OrderQueryServiceImplBase() {
        val requestedOrderIds = CopyOnWriteArrayList<Long>()

        @Volatile
        var items: List<OrderItemResponse> = emptyList()

        override fun findOrderItemsByOrderId(request: OrderIdRequest, responseObserver: StreamObserver<OrderItemListResponse>) {
            requestedOrderIds.add(request.orderId)
            responseObserver.onNext(OrderItemListResponse.newBuilder().addAllItems(items).build())
            responseObserver.onCompleted()
        }
    }

    companion object {
        private const val ORDER_ID = 10L
    }
}
