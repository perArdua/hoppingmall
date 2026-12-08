package com.hoppingmall.product.grpc

import com.hoppingmall.order.grpc.OrderItemIdRequest
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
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
import java.util.concurrent.TimeUnit

@DisplayName("GrpcOrderQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcOrderQueryAdapterTest {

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
    fun 주문상품_응답의_구매자_id를_옮긴다() {
        service.response = orderItemResponse().setBuyerId(7L).build()

        val info = adapter().findOrderItemById(1L)!!

        assertThat(service.requestedIds).containsExactly(1L)
        assertThat(info.id).isEqualTo(1L)
        assertThat(info.orderId).isEqualTo(10L)
        assertThat(info.productPrice).isEqualByComparingTo("10000")
        assertThat(info.buyerId).isEqualTo(7L)
    }

    @Test
    fun 구매자_id가_오지_않으면_null로_둔다() {
        service.response = orderItemResponse().build()

        val info = adapter().findOrderItemById(1L)!!

        assertThat(info.buyerId).isNull()
        assertThat(info.totalPrice).isEqualByComparingTo(BigDecimal("10000"))
    }

    private fun adapter() = GrpcOrderQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))

    private fun orderItemResponse() = OrderItemResponse.newBuilder()
        .setId(1L)
        .setOrderId(10L)
        .setSellerId(3L)
        .setProductId(100L)
        .setProductName("테스트 상품")
        .setProductPrice("10000")
        .setQuantity(1)
        .setTotalPrice("10000")

    private class FakeOrderQueryService : OrderQueryServiceGrpc.OrderQueryServiceImplBase() {
        val requestedIds = mutableListOf<Long>()

        @Volatile
        var response: OrderItemResponse = OrderItemResponse.getDefaultInstance()

        override fun findOrderItemById(request: OrderItemIdRequest, responseObserver: StreamObserver<OrderItemResponse>) {
            requestedIds.add(request.orderItemId)
            responseObserver.onNext(response)
            responseObserver.onCompleted()
        }
    }
}
