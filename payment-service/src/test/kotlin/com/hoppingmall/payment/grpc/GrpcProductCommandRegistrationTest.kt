package com.hoppingmall.payment.grpc

import com.hoppingmall.payment.PaymentServiceApplication
import com.hoppingmall.payment.port.BreakerRecord
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.ProductCommandServer
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.payment.port.record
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
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import java.math.BigDecimal
import java.time.Duration

@DisplayName("payment-service에 등록된 재고 증가와 환불 통계 포트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcProductCommandRegistrationTest {

    @Volatile
    private var answer: () -> Unit = {}
    private val product = ProductCommandServer { answer() }

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withInitializer { context -> scanProductCommands(context as BeanDefinitionRegistry) }
        .withPropertyValues(
            "internal.service.token=test-internal-token",
            "management.tracing.enabled=false",
            "grpc.client.product-service.address=static://127.0.0.1:${product.port}"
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
    fun stop() = product.close()

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 두_포트는_서킷_브레이커가_걸린_gRPC_어댑터_하나씩이고_부를_때마다_5초_기한을_준다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            val ports = listOf(context.getBean(InventoryCommandPort::class.java), context.getBean(ProductStatisticsPort::class.java))

            assertThat(ports).allMatch { AopUtils.isAopProxy(it) }
            assertThat(ports.map { AopUtils.getTargetClass(it) })
                .containsExactly(GrpcInventoryCommandAdapter::class.java, GrpcProductStatisticsAdapter::class.java)

            commandsOf(context).forEach { (_, send) -> send() }
            product.timeLeft.clear()
            commandsOf(context).forEach { (_, send) -> send() }

            assertThat(product.timeLeft).hasSize(3).allSatisfy {
                assertThat(it).isBetween(Duration.ofMillis(4_100), Duration.ofSeconds(5))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 답이_아닌_실패는_한_번만_닿고_서킷이_실패_하나로_세며_요청에_대한_답은_세지_않는다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            val registry = context.getBean(CircuitBreakerRegistry::class.java)

            (FAILURES.associateWith { BreakerRecord(failed = 1) } + REQUEST_ANSWERS.associateWith { BreakerRecord() })
                .forEach { (code, expected) ->
                    answer = { throw code.toStatus().asRuntimeException() }
                    commandsOf(context).forEach { (breakerName, send) ->
                        registry.allCircuitBreakers.forEach { it.reset() }
                        product.increases.clear()
                        product.refunds.clear()

                        assertThat(Status.fromThrowable(catchThrowable(send)).code).isEqualTo(code)

                        assertThat(product.increases.size + product.refunds.size).`as`("%s %s", breakerName, code).isEqualTo(1)
                        assertThat(registry.circuitBreaker(breakerName).record().copy(slow = 0))
                            .`as`("%s %s", breakerName, code).isEqualTo(expected)
                    }
                }
        }
    }

    private fun commandsOf(context: ApplicationContext): List<Pair<String, () -> Unit>> {
        val inventory = context.getBean(InventoryCommandPort::class.java)
        val statistics = context.getBean(ProductStatisticsPort::class.java)
        return listOf(
            "inventory-command" to { inventory.increaseStock(101L, 3, "key-1") },
            "product-statistics-command" to { statistics.incrementRefundStats(101L, 3L, BigDecimal("5000"), "key-1-stat") },
            "product-statistics-command" to {
                statistics.incrementRefundStats(101L, 3L, BigDecimal("5000"), BigDecimal("3000"), "key-1-stat")
            }
        )
    }

    private fun scanProductCommands(registry: BeanDefinitionRegistry) {
        val scanned = PaymentServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !PRODUCT_COMMAND_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val PRODUCT_COMMAND_CLASS =
            Regex(""".+\.(\w*(InventoryCommand|ProductStatistics)Adapter|grpc\.(GrpcClient\w*|QueryRetry|GrpcRetry)Config)""")
        val FAILURES = listOf(
            Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL,
            Status.Code.UNKNOWN, Status.Code.UNIMPLEMENTED, Status.Code.RESOURCE_EXHAUSTED, Status.Code.ABORTED
        )
        val REQUEST_ANSWERS = listOf(
            Status.Code.INVALID_ARGUMENT, Status.Code.NOT_FOUND, Status.Code.UNAUTHENTICATED,
            Status.Code.PERMISSION_DENIED, Status.Code.FAILED_PRECONDITION
        )
    }
}
