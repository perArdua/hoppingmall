package com.hoppingmall.product.grpc

import com.hoppingmall.order.grpc.CartAggregateResponse
import com.hoppingmall.order.grpc.CartAggregation as CartAggregationMessage
import com.hoppingmall.order.grpc.CartItemQueryServiceGrpc
import com.hoppingmall.order.grpc.Empty
import com.hoppingmall.product.statistics.port.CartAggregation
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
import java.util.concurrent.TimeUnit

@DisplayName("GrpcCartItemQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcCartItemQueryAdapterTest {

    private val service = FakeCartItemQueryService()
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
    fun 장바구니_집계_응답의_상품과_구매자_수를_옮긴다() {
        service.aggregations = listOf(aggregation(1L, 10L), aggregation(2L, 5L))

        val result = adapter().aggregateCartByProduct()

        assertThat(result).containsExactly(
            CartAggregation(productId = 1L, buyerCount = 10L),
            CartAggregation(productId = 2L, buyerCount = 5L)
        )
    }

    @Test
    fun 장바구니_집계_응답이_비어_있으면_빈_목록을_돌려준다() {
        service.aggregations = emptyList()

        val result = adapter().aggregateCartByProduct()

        assertThat(result).isEmpty()
    }

    private fun adapter() = GrpcCartItemQueryAdapter(CartItemQueryServiceGrpc.newBlockingStub(channel))

    private fun aggregation(productId: Long, buyerCount: Long): CartAggregationMessage =
        CartAggregationMessage.newBuilder().setProductId(productId).setBuyerCount(buyerCount).build()

    private class FakeCartItemQueryService : CartItemQueryServiceGrpc.CartItemQueryServiceImplBase() {
        @Volatile
        var aggregations: List<CartAggregationMessage> = emptyList()

        override fun aggregateCartByProduct(request: Empty, responseObserver: StreamObserver<CartAggregateResponse>) {
            responseObserver.onNext(CartAggregateResponse.newBuilder().addAllAggregations(aggregations).build())
            responseObserver.onCompleted()
        }
    }
}
