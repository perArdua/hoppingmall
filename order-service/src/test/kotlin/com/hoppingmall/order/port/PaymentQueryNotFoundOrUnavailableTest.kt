package com.hoppingmall.order.port

import com.hoppingmall.order.grpc.GrpcPaymentQueryAdapter
import com.hoppingmall.payment.grpc.PaymentQueryServiceGrpc
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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

@DisplayName("환불이 쓰는 결제 조회의 결제 없음과 조회 불가 구분")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(classes = [PaymentQueryNotFoundOrUnavailableTest.TestConfig::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
class PaymentQueryNotFoundOrUnavailableTest {

    @Autowired
    private lateinit var grpcAdapter: GrpcPaymentQueryAdapter

    @Autowired
    private lateinit var paymentStub: PaymentQueryServiceGrpc.PaymentQueryServiceBlockingStub

    @Autowired
    private lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @BeforeEach
    fun setUp() {
        Mockito.reset(paymentStub)
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun gRPC_결제_조회가_재시도를_다_써도_UNAVAILABLE이면_조회_불가_예외를_던진다() {
        whenever(paymentStub.findPaymentByOrderId(any())).thenThrow(StatusRuntimeException(Status.UNAVAILABLE))
        whenever(paymentStub.findPaymentById(any())).thenThrow(StatusRuntimeException(Status.UNAVAILABLE))

        assertThatThrownBy { grpcAdapter.findByOrderId(ORDER_ID) }
            .isInstanceOf(PaymentQueryUnavailableException::class.java)
        assertThatThrownBy { grpcAdapter.findById(PAYMENT_ID) }
            .isInstanceOf(PaymentQueryUnavailableException::class.java)
    }

    @Test
    fun gRPC_결제_서비스가_UNKNOWN이면_다시_조회하지_않고_조회_불가_예외를_던진다() {
        whenever(paymentStub.findPaymentByOrderId(any())).thenThrow(StatusRuntimeException(Status.UNKNOWN))

        assertThatThrownBy { grpcAdapter.findByOrderId(ORDER_ID) }
            .isInstanceOf(PaymentQueryUnavailableException::class.java)
        verify(paymentStub, times(1)).findPaymentByOrderId(any())
    }

    @Test
    fun gRPC_서킷이_열려_있으면_조회_불가_예외를_던진다() {
        circuitBreakerRegistry.circuitBreaker("payment-query").transitionToOpenState()

        assertThatThrownBy { grpcAdapter.findByOrderId(ORDER_ID) }
            .isInstanceOf(PaymentQueryUnavailableException::class.java)
        Mockito.verifyNoInteractions(paymentStub)
    }

    @Test
    fun gRPC_NOT_FOUND는_결제_없음으로_null이고_서킷_실패로_세지_않는다() {
        whenever(paymentStub.findPaymentByOrderId(any())).thenThrow(StatusRuntimeException(Status.NOT_FOUND))
        whenever(paymentStub.findPaymentById(any())).thenThrow(StatusRuntimeException(Status.NOT_FOUND))

        repeat(10) {
            assertThat(grpcAdapter.findByOrderId(ORDER_ID)).isNull()
            assertThat(grpcAdapter.findById(PAYMENT_ID)).isNull()
        }

        val metrics = circuitBreakerRegistry.circuitBreaker("payment-query").metrics
        assertThat(metrics.numberOfFailedCalls).isZero()
    }

    @Configuration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun paymentQueryStub(): PaymentQueryServiceGrpc.PaymentQueryServiceBlockingStub = mock()

        @Bean
        fun grpcPaymentQueryAdapter(stub: PaymentQueryServiceGrpc.PaymentQueryServiceBlockingStub): GrpcPaymentQueryAdapter =
            GrpcPaymentQueryAdapter(stub)
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val PAYMENT_ID = 20L
    }
}
