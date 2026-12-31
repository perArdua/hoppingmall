package com.hoppingmall.order.grpc

import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import com.hoppingmall.product.grpc.ProductListResponse
import com.hoppingmall.product.grpc.ProductQueryServiceGrpc
import com.hoppingmall.product.grpc.ProductResponse
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.retry.RetryRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@DisplayName("gRPC 상품 조회 재시도와 재고 확정 재시도 분리")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(classes = [ProductQueryRetrySeparationTest.TestConfig::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
class ProductQueryRetrySeparationTest {

    @Autowired
    private lateinit var productQueryAdapter: GrpcProductQueryAdapter

    @Autowired
    private lateinit var inventoryCommandAdapter: GrpcInventoryCommandAdapter

    @Autowired
    private lateinit var stub: ProductQueryServiceGrpc.ProductQueryServiceBlockingStub

    @Autowired
    private lateinit var inventoryStub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub

    @Autowired
    private lateinit var retryRegistry: RetryRegistry

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @BeforeEach
    fun setUp() {
        Mockito.reset(stub)
        Mockito.reset(inventoryStub)
        whenever(inventoryStub.withDeadlineAfter(any(), any())).thenReturn(inventoryStub)
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun gRPC_상품_조회가_UNAVAILABLE로_한_번_실패하면_다시_조회해_상품을_돌려준다() {
        whenever(stub.findProductById(any()))
            .thenThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .thenReturn(ProductResponse.newBuilder().setId(PRODUCT_ID).setName("상품A").setPrice("5000.00").setSellerId(2L).build())

        val product = productQueryAdapter.findProductById(PRODUCT_ID)

        assertThat(product!!.id).isEqualTo(PRODUCT_ID)
        verify(stub, times(2)).findProductById(any())
    }

    @Test
    fun gRPC_상품_조회가_DEADLINE_EXCEEDED로_한_번_실패하면_다시_조회한다() {
        whenever(stub.findProductById(any()))
            .thenThrow(StatusRuntimeException(Status.DEADLINE_EXCEEDED))
            .thenReturn(ProductResponse.newBuilder().setId(PRODUCT_ID).setName("상품A").setPrice("5000.00").setSellerId(2L).build())

        val product = productQueryAdapter.findProductById(PRODUCT_ID)

        assertThat(product!!.id).isEqualTo(PRODUCT_ID)
        verify(stub, times(2)).findProductById(any())
    }

    @Test
    fun gRPC_상품_목록_조회가_UNAVAILABLE로_한_번_실패하면_다시_조회해_목록을_돌려준다() {
        whenever(stub.findProductsByIds(any()))
            .thenThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .thenReturn(
                ProductListResponse.newBuilder()
                    .addProducts(ProductResponse.newBuilder().setId(PRODUCT_ID).setName("상품A").setPrice("5000.00").setSellerId(2L).build())
                    .build()
            )

        val products = productQueryAdapter.findProductsByIds(listOf(PRODUCT_ID))

        assertThat(products.map { it.id }).containsExactly(PRODUCT_ID)
        verify(stub, times(2)).findProductsByIds(any())
    }

    @Test
    fun gRPC_상품_조회가_NOT_FOUND면_다시_조회하지_않고_없음으로_돌려준다() {
        whenever(stub.findProductById(any())).thenThrow(StatusRuntimeException(Status.NOT_FOUND))

        val product = productQueryAdapter.findProductById(PRODUCT_ID)

        assertThat(product).isNull()
        verify(stub, times(1)).findProductById(any())
    }

    @Test
    fun 재고_확정의_재시도는_상품_조회_재시도_인스턴스를_쓰지_않는다() {
        val queryRetriesBefore = retryRegistry.retry(PRODUCT_QUERY).metrics.numberOfSuccessfulCallsWithRetryAttempt
        whenever(inventoryStub.batchConfirmReservations(any()))
            .thenThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .thenReturn(
                BatchConfirmReservationsResponse.newBuilder()
                    .setConfirmed(BatchConfirmReservationsResponse.Confirmed.getDefaultInstance())
                    .build()
            )

        val confirmed = inventoryCommandAdapter.confirmReservations(listOf("rsv-1"))

        assertThat(confirmed).isTrue()
        verify(inventoryStub, times(2)).batchConfirmReservations(any())
        assertThat(retryRegistry.retry(PRODUCT_QUERY).metrics.numberOfSuccessfulCallsWithRetryAttempt)
            .isEqualTo(queryRetriesBefore)
    }

    @Configuration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun productQueryStub(): ProductQueryServiceGrpc.ProductQueryServiceBlockingStub = mock()

        @Bean
        fun grpcProductQueryAdapter(stub: ProductQueryServiceGrpc.ProductQueryServiceBlockingStub): GrpcProductQueryAdapter =
            GrpcProductQueryAdapter(stub)

        @Bean
        fun inventoryCommandStub(): InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub = mock()

        @Bean
        fun grpcInventoryCommandAdapter(
            stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub
        ): GrpcInventoryCommandAdapter = GrpcInventoryCommandAdapter(stub)
    }

    companion object {
        private const val PRODUCT_ID = 1L
        private const val PRODUCT_QUERY = "product-query-grpc"
    }
}
