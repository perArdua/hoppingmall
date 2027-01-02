package com.hoppingmall.product.grpc

import com.hoppingmall.order.grpc.DeliveredCheckRequest
import com.hoppingmall.order.grpc.DeliveredResponse
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderItemIdRequest
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.product.review.port.OrderItemInfo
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

    @Test
    fun 주문상품_응답의_값을_모두_옮긴다() {
        service.response = orderItemResponse().setBuyerId(7L).build()

        val info = adapter().findOrderItemById(1L)

        assertThat(info).isEqualTo(
            OrderItemInfo(
                id = 1L, orderId = 10L, sellerId = 3L, productId = 100L,
                productName = "테스트 상품", productPrice = BigDecimal("10000"),
                quantity = 1, totalPrice = BigDecimal("10000"), buyerId = 7L
            )
        )
    }

    @Test
    fun 배송_완료_확인은_주문_id와_구매자_id와_주문상품_id를_보내고_응답을_그대로_돌려준다() {
        service.delivered = true
        val whenDelivered = adapter().isDelivered(10L, 7L, 1L)
        service.delivered = false
        val whenNotDelivered = adapter().isDelivered(10L, 7L, 1L)

        assertThat(whenDelivered).isTrue()
        assertThat(whenNotDelivered).isFalse()
        assertThat(service.deliveredChecks).containsExactly(Triple(10L, 7L, 1L), Triple(10L, 7L, 1L))
    }

    @Test
    fun 주문별_상품_목록_조회는_주문_id를_보내고_항목마다_값을_옮긴다() {
        service.items = listOf(
            orderItemResponse().build(),
            orderItemResponse()
                .setId(2L).setSellerId(4L).setProductId(200L).setProductName("다른 상품")
                .setProductPrice("5000").setQuantity(3).setTotalPrice("15000")
                .build()
        )

        val infos = adapter().findOrderItemsByOrderId(10L)

        assertThat(service.requestedOrderIds).containsExactly(10L)
        assertThat(infos).containsExactly(
            OrderItemInfo(
                id = 1L, orderId = 10L, sellerId = 3L, productId = 100L,
                productName = "테스트 상품", productPrice = BigDecimal("10000"),
                quantity = 1, totalPrice = BigDecimal("10000")
            ),
            OrderItemInfo(
                id = 2L, orderId = 10L, sellerId = 4L, productId = 200L,
                productName = "다른 상품", productPrice = BigDecimal("5000"),
                quantity = 3, totalPrice = BigDecimal("15000")
            )
        )
    }

    @Test
    fun 주문별_상품_목록_응답이_비어_있으면_빈_목록을_돌려준다() {
        service.items = emptyList()

        val infos = adapter().findOrderItemsByOrderId(10L)

        assertThat(infos).isEmpty()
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

        val deliveredChecks = CopyOnWriteArrayList<Triple<Long, Long, Long?>>()
        val requestedOrderIds = CopyOnWriteArrayList<Long>()

        @Volatile
        var delivered: Boolean = false

        @Volatile
        var items: List<OrderItemResponse> = emptyList()

        override fun findOrderItemById(request: OrderItemIdRequest, responseObserver: StreamObserver<OrderItemResponse>) {
            requestedIds.add(request.orderItemId)
            responseObserver.onNext(response)
            responseObserver.onCompleted()
        }

        override fun isDelivered(request: DeliveredCheckRequest, responseObserver: StreamObserver<DeliveredResponse>) {
            deliveredChecks.add(Triple(request.orderId, request.buyerId, request.orderItemId.takeIf { request.hasOrderItemId() }))
            responseObserver.onNext(DeliveredResponse.newBuilder().setDelivered(delivered).build())
            responseObserver.onCompleted()
        }

        override fun findOrderItemsByOrderId(request: OrderIdRequest, responseObserver: StreamObserver<OrderItemListResponse>) {
            requestedOrderIds.add(request.orderId)
            responseObserver.onNext(OrderItemListResponse.newBuilder().addAllItems(items).build())
            responseObserver.onCompleted()
        }
    }
}
