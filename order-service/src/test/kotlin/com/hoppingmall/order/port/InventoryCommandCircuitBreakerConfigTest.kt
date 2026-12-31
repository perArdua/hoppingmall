package com.hoppingmall.order.port

import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.core.io.ClassPathResource
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.function.Predicate

@DisplayName("재고 명령 서킷 브레이커 설정 검증")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InventoryCommandCircuitBreakerConfigTest {

    private val properties: Properties = YamlPropertiesFactoryBean()
        .apply { setResources(ClassPathResource("application.yml")) }
        .getObject()!!

    @Test
    fun 재고_명령_서킷은_기본_설정을_쓰고_세지_않을_거절은_포트_예외로만_정한다() {
        assertThat(properties.getProperty("$INVENTORY_COMMAND.baseConfig")).isEqualTo("default")
        assertThat(properties.getProperty("$INVENTORY_COMMAND.ignoreExceptionPredicate"))
            .isEqualTo(InventoryRefusalPredicate::class.java.name)
        assertThat(properties.stringPropertyNames()).noneMatch { it.startsWith("$INVENTORY_COMMAND.ignoreExceptions") }
    }

    @Test
    fun 설정된_서킷은_gRPC로_온_거절을_창_크기만큼_연속으로_받아도_닫혀_있다() {
        listOf(
            InventorySoldOutException(),
            InventoryBusyException("INV005"),
            InventoryBusyException("INV006"),
            ReservationKeyConflictException(),
            InventoryRequestRefusedException(InventoryRefusalStatus.INVALID_REQUEST, "INV007"),
            InventoryRequestRefusedException(InventoryRefusalStatus.NOT_FOUND, "INV001"),
            InventoryRequestRefusedException(InventoryRefusalStatus.UNTRUSTED_CALLER, null)
        ).forEach { refusal ->
            val circuitBreaker = circuitBreakerFromYaml()

            repeat(windowSize()) { circuitBreaker.onError(100, TimeUnit.MILLISECONDS, refusal) }

            assertThat(circuitBreaker.state).describedAs("%s", refusal).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 설정된_서킷은_gRPC로_온_저장_충돌과_실패를_창_크기만큼_연속으로_받으면_열린다() {
        val failures = Status.Code.entries.filter { it != Status.Code.OK }.map { StatusRuntimeException(it.toStatus()) } +
            listOf("C002", "C003", "INV004").map { InventoryRequestRefusedException(InventoryRefusalStatus.CONFLICT, it) } +
            RuntimeException("배치 재고 예약 응답 없음")

        failures.forEach { failure ->
            val circuitBreaker = circuitBreakerFromYaml()

            repeat(windowSize()) { circuitBreaker.onError(100, TimeUnit.MILLISECONDS, failure) }

            assertThat(circuitBreaker.state).describedAs("%s", failure).isEqualTo(CircuitBreaker.State.OPEN)
        }
    }

    private fun circuitBreakerFromYaml(): CircuitBreaker {
        val builder = CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(windowSize())
            .minimumNumberOfCalls(intProperty("minimumNumberOfCalls"))
            .failureRateThreshold(intProperty("failureRateThreshold").toFloat())
        properties.getProperty("$INVENTORY_COMMAND.ignoreExceptionPredicate")?.let {
            @Suppress("UNCHECKED_CAST")
            builder.ignoreException(Class.forName(it).getDeclaredConstructor().newInstance() as Predicate<Throwable>)
        }
        val config = builder.build()
        return CircuitBreakerRegistry.of(config).circuitBreaker("inventory-command")
    }

    private fun windowSize(): Int = intProperty("slidingWindowSize")

    private fun intProperty(name: String): Int =
        properties.getProperty("$DEFAULT_CONFIG.$name").toInt()

    companion object {
        private const val DEFAULT_CONFIG = "resilience4j.circuitbreaker.configs.default"
        private const val INVENTORY_COMMAND = "resilience4j.circuitbreaker.instances.inventory-command"
    }
}
