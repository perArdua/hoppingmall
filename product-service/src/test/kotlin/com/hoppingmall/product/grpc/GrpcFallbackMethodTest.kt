package com.hoppingmall.product.grpc

import com.hoppingmall.common.resilience.FallbackMethodCheck
import com.hoppingmall.common.resilience.SimultaneousCalls
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.product.ProductServiceApplication
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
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
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration

@DisplayName("gRPC 조회가 실패했을 때의 대체 메서드")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(classes = [GrpcFallbackMethodTest.TestConfig::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
class GrpcFallbackMethodTest {

    @Autowired
    private lateinit var adapter: GrpcOrderQueryAdapter

    @Autowired
    private lateinit var stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub

    @Test
    fun 주문_서비스가_동시에_실패해도_모두_주문_조회_불가로_알린다() {
        whenever(stub.isDelivered(any())).thenAnswer { throw StatusRuntimeException(Status.UNKNOWN) }

        val outcomes = SimultaneousCalls.outcomes(GrpcOrderQueryAdapter::class.java) { adapter.isDelivered(1L, 2L) }

        assertThat(outcomes).containsOnlyKeys("OrderQueryUnavailableException")
    }

    @Test
    fun 지정한_대체_메서드는_모두_라이브러리가_찾을_수_있고_public이다() {
        FallbackMethodCheck.assertFallbacksOfMainClasses(ProductServiceApplication::class.java)
    }

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = [QueryRetryConfig::class], resourcePattern = "QueryRetryConfig.class")
    class TestConfig {
        @Bean
        fun stub(): OrderQueryServiceGrpc.OrderQueryServiceBlockingStub = mock(stubOnly = true)

        @Bean
        fun adapter(stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub): GrpcOrderQueryAdapter = GrpcOrderQueryAdapter(stub)
    }
}
