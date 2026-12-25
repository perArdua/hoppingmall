package com.hoppingmall.order.grpc

import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.product.grpc.ProductIdRequest
import com.hoppingmall.product.grpc.ProductIdsRequest
import com.hoppingmall.product.grpc.ProductListResponse
import com.hoppingmall.product.grpc.ProductQueryServiceGrpc
import com.hoppingmall.product.grpc.ProductResponse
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

@DisplayName("GrpcProductQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcProductQueryAdapterTest {

    private val service = FakeProductQueryService()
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
    fun 상품_단건_조회는_상품_id를_보내고_응답의_값을_모두_옮긴다() {
        service.product = product(1L, "상품A", "10000.00", sellerId = 5L)
            .setImageUrl("http://example.com/img.jpg")
            .setStatus("AVAILABLE")
            .setStockQuantity(7)
            .setWithdrawalRestricted(true)
            .setWithdrawalRestrictionReason("CUSTOM_MADE")
            .build()

        val info = adapter().findProductById(1L)

        assertThat(service.requestedIds).containsExactly(1L)
        assertThat(info).isEqualTo(
            ProductInfo(
                id = 1L, name = "상품A", price = BigDecimal("10000.00"), sellerId = 5L,
                imageUrl = "http://example.com/img.jpg", status = "AVAILABLE", stockQuantity = 7,
                withdrawalRestricted = true, withdrawalRestrictionReason = "CUSTOM_MADE"
            )
        )
    }

    @Test
    fun 상품_단건_응답에_이미지_주소와_제한_사유가_비어_있으면_null로_옮긴다() {
        service.product = product(1L, "상품A", "10000.00", sellerId = 5L)
            .setStatus("SOLD_OUT")
            .setStockQuantity(0)
            .build()

        val info = adapter().findProductById(1L)

        assertThat(info).isEqualTo(
            ProductInfo(
                id = 1L, name = "상품A", price = BigDecimal("10000.00"), sellerId = 5L,
                imageUrl = null, status = "SOLD_OUT", stockQuantity = 0,
                withdrawalRestricted = false, withdrawalRestrictionReason = null
            )
        )
    }

    @Test
    fun 상품_목록_조회는_상품_id들을_보내고_상품마다_값을_옮긴다() {
        service.products = listOf(
            product(1L, "상품A", "10000.00", sellerId = 5L).setStatus("AVAILABLE").setStockQuantity(3).build(),
            product(2L, "상품B", "20000.00", sellerId = 6L)
                .setStatus("SOLD_OUT")
                .setWithdrawalRestricted(true)
                .setWithdrawalRestrictionReason("PERISHABLE")
                .build()
        )

        val infos = adapter().findProductsByIds(listOf(1L, 2L))

        assertThat(service.requestedIdLists).containsExactly(listOf(1L, 2L))
        assertThat(infos).containsExactly(
            ProductInfo(
                id = 1L, name = "상품A", price = BigDecimal("10000.00"), sellerId = 5L,
                status = "AVAILABLE", stockQuantity = 3
            ),
            ProductInfo(
                id = 2L, name = "상품B", price = BigDecimal("20000.00"), sellerId = 6L,
                status = "SOLD_OUT", stockQuantity = 0,
                withdrawalRestricted = true, withdrawalRestrictionReason = "PERISHABLE"
            )
        )
    }

    @Test
    fun 상품_목록_응답이_비어_있으면_빈_목록을_돌려준다() {
        service.products = emptyList()

        val infos = adapter().findProductsByIds(listOf(1L, 2L))

        assertThat(infos).isEmpty()
    }

    private fun adapter() = GrpcProductQueryAdapter(ProductQueryServiceGrpc.newBlockingStub(channel))

    private fun product(id: Long, name: String, price: String, sellerId: Long) = ProductResponse.newBuilder()
        .setId(id)
        .setName(name)
        .setPrice(price)
        .setSellerId(sellerId)

    private class FakeProductQueryService : ProductQueryServiceGrpc.ProductQueryServiceImplBase() {
        val requestedIds = CopyOnWriteArrayList<Long>()
        val requestedIdLists = CopyOnWriteArrayList<List<Long>>()

        @Volatile
        var product: ProductResponse = ProductResponse.getDefaultInstance()

        @Volatile
        var products: List<ProductResponse> = emptyList()

        override fun findProductById(request: ProductIdRequest, responseObserver: StreamObserver<ProductResponse>) {
            requestedIds.add(request.productId)
            responseObserver.onNext(product)
            responseObserver.onCompleted()
        }

        override fun findProductsByIds(request: ProductIdsRequest, responseObserver: StreamObserver<ProductListResponse>) {
            requestedIdLists.add(request.productIdsList.toList())
            responseObserver.onNext(ProductListResponse.newBuilder().addAllProducts(products).build())
            responseObserver.onCompleted()
        }
    }
}
