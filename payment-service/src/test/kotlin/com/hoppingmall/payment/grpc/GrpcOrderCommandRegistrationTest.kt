package com.hoppingmall.payment.grpc

import com.hoppingmall.payment.PaymentServiceApplication
import com.hoppingmall.payment.port.BreakerRecord
import com.hoppingmall.payment.port.OrderCloseAnswerServer
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.failure
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.record
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import net.devh.boot.grpc.client.autoconfigure.GrpcClientAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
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
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import java.time.Duration

@DisplayName("payment-service에 등록된 주문 명령 포트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcOrderCommandRegistrationTest {

    private val order = OrderCloseAnswerServer()

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withInitializer { context -> scanOrderCommand(context as BeanDefinitionRegistry) }
        .withPropertyValues(
            "internal.service.token=test-internal-token",
            "management.tracing.enabled=false",
            "grpc.client.order-service.address=static://127.0.0.1:${order.port}"
        )
        .withConfiguration(
            AutoConfigurations.of(
                PropertyPlaceholderAutoConfiguration::class.java,
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java,
                GrpcClientAutoConfiguration::class.java
            )
        )

    @AfterEach
    fun stop() = order.close()

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 주문_명령_포트는_서킷_브레이커가_걸린_gRPC_어댑터_하나이고_부를_때마다_5초_기한과_내부_토큰을_싣는다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            val port = context.getBean(OrderCommandPort::class.java)

            assertThat(AopUtils.isAopProxy(port)).isTrue()
            assertThat(AopUtils.getTargetClass(port)).isEqualTo(GrpcOrderCommandAdapter::class.java)

            assertThat(port.cancelOrder(ORDER_ID)).isTrue()
            order.timeLeft.clear()
            assertThat(port.cancelOrder(ORDER_ID)).isTrue()

            assertThat(order.timeLeft.single()).isBetween(Duration.ofMillis(4_100), Duration.ofSeconds(5))
            assertThat(order.received.map { it.internalToken }).containsOnly("test-internal-token")
            assertThat(breaker(context).record().succeeded).isEqualTo(2)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 답이_아닌_실패는_한_번만_닿고_서킷이_실패_하나로_세며_요청에_대한_답은_세지_않는다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            val port = context.getBean(OrderCommandPort::class.java)

            (FAILURES.associateWith { BreakerRecord(failed = 1) } + REQUEST_ANSWERS.associateWith { BreakerRecord() })
                .forEach { (code, expected) ->
                    breaker(context).reset()
                    order.answers(failure(code))

                    assertThat(Status.fromThrowable(catchThrowable { port.cancelOrder(ORDER_ID) }).code).isEqualTo(code)

                    assertThat(order.received).`as`("%s", code).hasSize(1)
                    assertThat(breaker(context).record().copy(slow = 0)).`as`("%s", code).isEqualTo(expected)
                }
        }
    }

    private fun breaker(context: ApplicationContext): CircuitBreaker =
        context.getBean(CircuitBreakerRegistry::class.java).circuitBreaker("order-command")

    private fun scanOrderCommand(registry: BeanDefinitionRegistry) {
        val scanned = PaymentServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !ORDER_COMMAND_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val ORDER_COMMAND_CLASS = Regex(""".+\.(\w*OrderCommandAdapter|grpc\.(GrpcClient\w*|QueryRetry|GrpcRetry)Config)""")
        val FAILURES = listOf(
            Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL,
            Status.Code.UNKNOWN, Status.Code.UNIMPLEMENTED, Status.Code.RESOURCE_EXHAUSTED, Status.Code.CANCELLED
        )
        val REQUEST_ANSWERS = listOf(
            Status.Code.INVALID_ARGUMENT, Status.Code.NOT_FOUND, Status.Code.UNAUTHENTICATED,
            Status.Code.PERMISSION_DENIED, Status.Code.FAILED_PRECONDITION, Status.Code.ABORTED
        )
        const val ORDER_ID = 7L
    }
}
