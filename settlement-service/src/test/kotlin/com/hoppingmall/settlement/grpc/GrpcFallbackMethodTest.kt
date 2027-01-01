package com.hoppingmall.settlement.grpc

import com.hoppingmall.common.resilience.FallbackMethodCheck
import com.hoppingmall.common.resilience.SimultaneousCalls
import com.hoppingmall.settlement.SettlementServiceApplication
import com.hoppingmall.user.grpc.SellerQueryServiceGrpc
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
    private lateinit var adapter: GrpcSellerQueryAdapter

    @Autowired
    private lateinit var stub: SellerQueryServiceGrpc.SellerQueryServiceBlockingStub

    @Test
    fun 사용자_서비스가_동시에_실패해도_모두_통신_오류로_알린다() {
        whenever(stub.findSellerByUserId(any())).thenAnswer { throw StatusRuntimeException(Status.UNKNOWN) }

        val outcomes = SimultaneousCalls.outcomes(GrpcSellerQueryAdapter::class.java) { adapter.findByUserId(1L) }

        assertThat(outcomes).containsOnlyKeys("ServiceCommunicationException")
    }

    @Test
    fun 지정한_대체_메서드는_모두_라이브러리가_찾을_수_있고_public이다() {
        FallbackMethodCheck.assertFallbacksOfMainClasses(SettlementServiceApplication::class.java)
    }

    @Configuration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun stub(): SellerQueryServiceGrpc.SellerQueryServiceBlockingStub = mock(stubOnly = true, defaultAnswer = Answers.RETURNS_SELF)

        @Bean
        fun adapter(stub: SellerQueryServiceGrpc.SellerQueryServiceBlockingStub): GrpcSellerQueryAdapter = GrpcSellerQueryAdapter(stub)
    }
}
