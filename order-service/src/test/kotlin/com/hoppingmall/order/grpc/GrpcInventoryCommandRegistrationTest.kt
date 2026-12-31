package com.hoppingmall.order.grpc

import com.hoppingmall.order.OrderServiceApplication
import com.hoppingmall.order.port.BreakerRecord
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.ReserveAnswerServer
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.failure
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.reserved
import com.hoppingmall.order.port.record
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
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
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import java.time.Duration

@DisplayName("order-service에 등록된 재고 명령 포트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcInventoryCommandRegistrationTest {

    private val product = ReserveAnswerServer()

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withInitializer { context -> scanInventoryCommand(context as BeanDefinitionRegistry) }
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
    fun stop() {
        product.close()
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 재고_명령_포트는_서킷_브레이커가_걸린_gRPC_어댑터이고_예약마다_6초_기한을_준다(profile: String) {
        product.answers(reserved(100L to "rsv-1"))

        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            assertThat(context).hasNotFailed()
            val port = context.getBean(InventoryCommandPort::class.java)
            assertThat(AopUtils.getTargetClass(port)).isEqualTo(GrpcInventoryCommandAdapter::class.java)

            assertThat(port.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))

            assertThat(product.timeLeft.single()).isBetween(Duration.ofMillis(5_100), Duration.ofSeconds(6))
            assertThat(breaker(context.getBean(CircuitBreakerRegistry::class.java)).record().succeeded).isEqualTo(1)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 등록된_채널은_스스로_다시_보내지_않아_어댑터가_정한_횟수만_상품_서비스에_닿는다(profile: String) {
        contextRunner.withPropertyValues("spring.profiles.active=$profile").run { context ->
            val port = context.getBean(InventoryCommandPort::class.java)
            val breaker = breaker(context.getBean(CircuitBreakerRegistry::class.java))
            val sentByAdapter = mapOf(
                Status.Code.UNAVAILABLE to 2,
                Status.Code.DEADLINE_EXCEEDED to 2,
                Status.Code.INTERNAL to 1,
                Status.Code.UNKNOWN to 1,
                Status.Code.RESOURCE_EXHAUSTED to 1,
                Status.Code.ABORTED to 1
            )

            sentByAdapter.forEach { (code, sent) ->
                breaker.reset()
                product.answers(failure(code))

                assertThat(catchThrowable { port.batchReserveStock(ITEMS) }).isNotNull()

                assertThat(product.received).`as`("%s", code).hasSize(sent)
                assertThat(breaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = if (code == Status.Code.ABORTED) 0 else 1))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 확정만_답이_없을_때_세_번까지_보내고_취소와_증가는_한_번만_보내며_보낼_때마다_새_6초를_준다(profile: String) {
        StockCommandServer().use { stock ->
            contextRunner.withPropertyValues(
                "spring.profiles.active=$profile",
                "grpc.client.product-service.address=static://127.0.0.1:${stock.port}"
            ).run { context ->
                val port = context.getBean(InventoryCommandPort::class.java)
                val breaker = breaker(context.getBean(CircuitBreakerRegistry::class.java))
                val confirm = { port.confirmReservations(listOf("rsv-1")) }
                val sentOnce = listOf<() -> Any>(
                    { port.cancelReservations(listOf("rsv-1")) },
                    { port.cancelConfirmedReservations(listOf("rsv-1")) },
                    { port.increaseStock(100L, 1, "key-1") }
                )

                Status.Code.entries.filter { it != Status.Code.OK }.forEach { code ->
                    val confirmed = if (code in setOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)) 3 else 1
                    (listOf(confirm to confirmed) + sentOnce.map { it to 1 }).forEach { (send, sent) ->
                        breaker.reset()
                        stock.answers(StatusRuntimeException(code.toStatus()))
                        assertThat(catchThrowable { send() }).isNotNull()
                        assertThat(stock.received).`as`("%s", code).hasSize(sent)
                        assertThat(stock.timeLeft).hasSize(sent)
                            .allSatisfy { assertThat(it).isBetween(Duration.ofMillis(5_100), Duration.ofSeconds(6)) }
                        assertThat(breaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = if (code in NOT_COUNTED) 0 else sent))
                    }
                }
            }
        }
    }

    private fun breaker(registry: CircuitBreakerRegistry): CircuitBreaker = registry.circuitBreaker("inventory-command")

    private fun scanInventoryCommand(registry: BeanDefinitionRegistry) {
        val scanned = OrderServiceApplication::class.java.getAnnotation(SpringBootApplication::class.java).scanBasePackages
        ClassPathBeanDefinitionScanner(registry).apply {
            addExcludeFilter { reader, _ -> !INVENTORY_COMMAND_CLASS.matches(reader.classMetadata.className) }
        }.scan(*scanned)
    }

    private companion object {
        val INVENTORY_COMMAND_CLASS = Regex(""".+\.grpc\.Grpc(InventoryCommandAdapter|Client\w*Config)""")
        val ITEMS = listOf(100L to 1)
        val NOT_COUNTED = setOf(
            Status.Code.INVALID_ARGUMENT, Status.Code.NOT_FOUND, Status.Code.UNAUTHENTICATED, Status.Code.ABORTED
        )
    }
}
