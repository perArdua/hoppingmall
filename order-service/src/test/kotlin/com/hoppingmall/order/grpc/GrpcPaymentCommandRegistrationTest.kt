package com.hoppingmall.order.grpc

import com.hoppingmall.order.OrderServiceApplication
import com.hoppingmall.order.port.BreakerRecord
import com.hoppingmall.order.port.PaymentCancelAnswerServer
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.cancelled
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.failure
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentCommandPort
import com.hoppingmall.order.port.record
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import java.time.Duration

@DisplayName("order-service에 등록된 결제 명령 포트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcPaymentCommandRegistrationTest {

    private val payment = PaymentCancelAnswerServer()

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withInitializer { context -> scanPaymentCommand(context as BeanDefinitionRegistry) }
        .withPropertyValues(
            "internal.service.token=test-internal-token",
            "management.tracing.enabled=false",
            "grpc.client.payment-service.address=static://127.0.0.1:${payment.port}"
        )
        .withConfiguration(
            AutoConfigurations.of(
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java,
                GrpcClientAutoConfiguration::class.java
            )
        )

    @AfterEach
    fun stop() = payment.close()

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 결제_명령_포트는_서킷_브레이커가_걸린_gRPC_어댑터_하나이고_부를_때마다_5초_기한을_준다(profile: String) {
        payment.answers(cancelled())

        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            val port = context.getBean(PaymentCommandPort::class.java)

            assertThat(AopUtils.isAopProxy(port)).isTrue()
            assertThat(AopUtils.getTargetClass(port)).isEqualTo(GrpcPaymentCommandAdapter::class.java)
            assertThat(port.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.CANCELLED)
            assertThat(payment.timeLeft.single()).isBetween(Duration.ofMillis(4_100), Duration.ofSeconds(5))
            assertThat(breaker(context.getBean(CircuitBreakerRegistry::class.java)).record().succeeded).isEqualTo(1)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 답을_받지_못해도_결제_서비스에는_한_번만_닿고_FAILED이며_서킷은_실패_하나로_센다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            val port = context.getBean(PaymentCommandPort::class.java)
            val breaker = breaker(context.getBean(CircuitBreakerRegistry::class.java))

            FAILURES.forEach { code ->
                breaker.reset()
                payment.answers(failure(code))

                assertThat(port.cancelPayment(ORDER_ID)).`as`("%s", code).isEqualTo(PaymentCancellationResult.FAILED)

                assertThat(payment.received).`as`("%s", code).containsExactly(ORDER_ID)
                assertThat(breaker.record().copy(slow = 0)).`as`("%s", code).isEqualTo(BreakerRecord(failed = 1))
            }
        }
    }

    private fun breaker(registry: CircuitBreakerRegistry): CircuitBreaker = registry.circuitBreaker("payment-command")

    private fun scanPaymentCommand(registry: BeanDefinitionRegistry) {
        val scanned = OrderServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !PAYMENT_COMMAND_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val PAYMENT_COMMAND_CLASS = Regex(""".+\.(\w*PaymentCommandAdapter|grpc\.GrpcClient\w*Config)""")
        val FAILURES = listOf(
            Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL,
            Status.Code.UNKNOWN, Status.Code.UNIMPLEMENTED, Status.Code.RESOURCE_EXHAUSTED
        )
        const val ORDER_ID = 7L
    }
}
