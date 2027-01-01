package com.hoppingmall.order.grpc

import com.hoppingmall.common.resilience.FallbackMethodCheck
import com.hoppingmall.common.resilience.SimultaneousCalls
import com.hoppingmall.order.OrderServiceApplication
import com.hoppingmall.product.grpc.ProductQueryServiceGrpc
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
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
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@DisplayName("gRPC 조회가 실패했을 때의 대체 메서드")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(classes = [GrpcFallbackMethodTest.TestConfig::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
class GrpcFallbackMethodTest {

    @Autowired
    private lateinit var adapter: GrpcProductQueryAdapter

    @Autowired
    private lateinit var stub: ProductQueryServiceGrpc.ProductQueryServiceBlockingStub

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @BeforeEach
    fun setUp() {
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun 없는_상품을_동시에_조회해도_모두_상품_없음으로_답한다() {
        whenever(stub.findProductById(any())).thenAnswer { throw StatusRuntimeException(Status.NOT_FOUND) }

        val outcomes = SimultaneousCalls.outcomes(GrpcProductQueryAdapter::class.java) { adapter.findProductById(1L) }

        assertThat(outcomes).containsOnlyKeys("null")
    }

    @Test
    fun 상품_서비스가_동시에_실패해도_모두_상품_조회_불가로_알린다() {
        whenever(stub.findProductsByIds(any())).thenAnswer { throw StatusRuntimeException(Status.UNKNOWN) }

        val outcomes = SimultaneousCalls.outcomes(GrpcProductQueryAdapter::class.java) { adapter.findProductsByIds(listOf(1L)) }

        assertThat(outcomes).containsOnlyKeys("ProductQueryUnavailableException")
    }

    @Test
    fun 지정한_대체_메서드는_모두_라이브러리가_찾을_수_있고_public이다() {
        FallbackMethodCheck.assertFallbacksOfMainClasses(OrderServiceApplication::class.java)
    }

    @Configuration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun stub(): ProductQueryServiceGrpc.ProductQueryServiceBlockingStub = mock(stubOnly = true)

        @Bean
        fun adapter(stub: ProductQueryServiceGrpc.ProductQueryServiceBlockingStub): GrpcProductQueryAdapter = GrpcProductQueryAdapter(stub)
    }
}
