package com.hoppingmall.order.port

import com.hoppingmall.order.grpc.GrpcPaymentQueryAdapter
import com.hoppingmall.payment.grpc.PaymentQueryServiceGrpc
import com.hoppingmall.payment.grpc.PaymentResponse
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

@DisplayName("상품·결제 조회의 일시 장애 재시도")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@SpringBootTest(classes = [QueryTransientFailureRetryTest.TestConfig::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
class QueryTransientFailureRetryTest {

    @Autowired
    private lateinit var grpcPaymentQueryAdapter: GrpcPaymentQueryAdapter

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
    fun gRPC_주문별_결제_조회가_UNAVAILABLE로_한_번_실패하면_다시_조회해_결제를_돌려준다() {
        whenever(paymentStub.findPaymentByOrderId(any()))
            .thenThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .thenReturn(PAYMENT_RESPONSE)

        val payment = grpcPaymentQueryAdapter.findByOrderId(ORDER_ID)

        assertThat(payment!!.id).isEqualTo(PAYMENT_ID)
        verify(paymentStub, times(2)).findPaymentByOrderId(any())
    }

    @Test
    fun gRPC_결제_단건_조회가_DEADLINE_EXCEEDED로_한_번_실패하면_다시_조회해_결제를_돌려준다() {
        whenever(paymentStub.findPaymentById(any()))
            .thenThrow(StatusRuntimeException(Status.DEADLINE_EXCEEDED))
            .thenReturn(PAYMENT_RESPONSE)

        val payment = grpcPaymentQueryAdapter.findById(PAYMENT_ID)

        assertThat(payment!!.id).isEqualTo(PAYMENT_ID)
        verify(paymentStub, times(2)).findPaymentById(any())
    }

    @Test
    fun gRPC_조회_불가를_구분하는_결제_조회가_UNAVAILABLE로_한_번_실패하면_다시_조회해_결제를_돌려준다() {
        whenever(paymentStub.findPaymentByOrderId(any()))
            .thenThrow(StatusRuntimeException(Status.UNAVAILABLE))
            .thenReturn(PAYMENT_RESPONSE)

        val payment = grpcPaymentQueryAdapter.findByOrderIdOrThrowIfUnavailable(ORDER_ID)

        assertThat(payment!!.id).isEqualTo(PAYMENT_ID)
        verify(paymentStub, times(2)).findPaymentByOrderId(any())
    }

    @Test
    fun gRPC_주문별_결제_조회가_재시도를_다_써도_UNAVAILABLE이면_세_번_부른_뒤_조회_불가_예외를_던진다() {
        whenever(paymentStub.findPaymentByOrderId(any())).thenThrow(StatusRuntimeException(Status.UNAVAILABLE))

        assertThatThrownBy { grpcPaymentQueryAdapter.findByOrderId(ORDER_ID) }
            .isInstanceOf(PaymentQueryUnavailableException::class.java)
        verify(paymentStub, times(3)).findPaymentByOrderId(any())
    }

    @Test
    fun gRPC_조회_불가를_구분하는_결제_조회가_재시도를_다_써도_UNAVAILABLE이면_세_번_부른_뒤_조회_불가_예외를_던진다() {
        whenever(paymentStub.findPaymentByOrderId(any())).thenThrow(StatusRuntimeException(Status.UNAVAILABLE))

        assertThatThrownBy { grpcPaymentQueryAdapter.findByOrderIdOrThrowIfUnavailable(ORDER_ID) }
            .isInstanceOf(PaymentQueryUnavailableException::class.java)
        verify(paymentStub, times(3)).findPaymentByOrderId(any())
    }

    @Test
    fun gRPC_결제_조회가_NOT_FOUND면_다시_조회하지_않고_없음으로_돌려준다() {
        whenever(paymentStub.findPaymentByOrderId(any())).thenThrow(StatusRuntimeException(Status.NOT_FOUND))

        val payment = grpcPaymentQueryAdapter.findByOrderIdOrThrowIfUnavailable(ORDER_ID)

        assertThat(payment).isNull()
        verify(paymentStub, times(1)).findPaymentByOrderId(any())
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
        private const val PAYMENT_ID = 5L
        private val PAYMENT_RESPONSE: PaymentResponse = PaymentResponse.newBuilder()
            .setId(PAYMENT_ID)
            .setOrderId(ORDER_ID)
            .setAmount("50000")
            .setPointAmount("0")
            .setStatus("SUCCESS")
            .build()
    }
}
