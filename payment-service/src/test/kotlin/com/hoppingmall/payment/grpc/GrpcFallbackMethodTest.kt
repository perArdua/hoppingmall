package com.hoppingmall.payment.grpc

import com.hoppingmall.common.resilience.FallbackMethodCheck
import com.hoppingmall.common.resilience.SimultaneousCalls
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.payment.PaymentServiceApplication
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@DisplayName("gRPC 조회가 실패했을 때의 대체 메서드")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcFallbackMethodTest {

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(
            AutoConfigurations.of(
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java
            )
        )
        .withUserConfiguration(TestConfig::class.java)

    @Test
    fun 주문_서비스가_동시에_실패해도_모두_주문_조회_실패로_알린다() {
        contextRunner.run { context ->
            val adapter = context.getBean(GrpcOrderSummaryQueryAdapter::class.java)
            val stub = context.getBean(OrderQueryServiceGrpc.OrderQueryServiceBlockingStub::class.java)
            whenever(stub.getOrderSummary(any())).thenAnswer { throw StatusRuntimeException(Status.UNKNOWN) }

            val outcomes = SimultaneousCalls.outcomes(GrpcOrderSummaryQueryAdapter::class.java) { adapter.findOrder(1L) }

            assertThat(outcomes).containsOnlyKeys("OrderSummaryQueryFailedException")
        }
    }

    @Test
    fun 지정한_대체_메서드는_모두_라이브러리가_찾을_수_있고_public이다() {
        FallbackMethodCheck.assertFallbacksOfMainClasses(PaymentServiceApplication::class.java)
    }

    @Configuration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun stub(): OrderQueryServiceGrpc.OrderQueryServiceBlockingStub = mock(stubOnly = true, defaultAnswer = Answers.RETURNS_SELF)

        @Bean
        fun adapter(stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub): GrpcOrderSummaryQueryAdapter = GrpcOrderSummaryQueryAdapter(stub)
    }
}
