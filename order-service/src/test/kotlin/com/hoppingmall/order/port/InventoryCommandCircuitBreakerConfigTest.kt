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
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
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
    fun 재고_명령_서킷은_기본_설정을_쓰고_404_400_429를_무시_예외로_둔다() {
        assertThat(properties.getProperty("$INVENTORY_COMMAND.baseConfig")).isEqualTo("default")
        assertThat(ignoredExceptionNames()).containsExactlyInAnyOrder(
            HttpClientErrorException.NotFound::class.java.name,
            HttpClientErrorException.BadRequest::class.java.name,
            HttpClientErrorException.TooManyRequests::class.java.name
        )
    }

    @Test
    fun 설정된_무시_예외로_만든_서킷은_429를_창_크기만큼_연속으로_받아도_닫혀_있다() {
        val circuitBreaker = circuitBreakerFromYaml()

        repeat(windowSize()) {
            circuitBreaker.onError(100, TimeUnit.MILLISECONDS, clientError(HttpStatus.TOO_MANY_REQUESTS))
        }

        assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
    }

    @Test
    fun 설정된_무시_예외로_만든_서킷은_같은_요청_키_충돌_409를_창_크기만큼_연속으로_받아도_닫혀_있다() {
        val circuitBreaker = circuitBreakerFromYaml()

        repeat(windowSize()) {
            circuitBreaker.onError(100, TimeUnit.MILLISECONDS, conflict("""{"code":"INV009","message":"내용이 다른 예약 요청","data":null}"""))
        }

        assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
    }

    @Test
    fun 같은_서킷은_요청_키_충돌이_아닌_409를_창_크기만큼_연속으로_받으면_열린다() {
        listOf("""{"code":"C002"}""", """{"code":"INV004"}""", "", "<html>conflict</html>").forEach { body ->
            val circuitBreaker = circuitBreakerFromYaml()

            repeat(windowSize()) {
                circuitBreaker.onError(100, TimeUnit.MILLISECONDS, conflict(body))
            }

            assertThat(circuitBreaker.state).describedAs("body=%s", body).isEqualTo(CircuitBreaker.State.OPEN)
        }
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

    @Test
    fun 같은_서킷은_5xx를_창_크기만큼_연속으로_받으면_열린다() {
        val circuitBreaker = circuitBreakerFromYaml()

        repeat(windowSize()) {
            circuitBreaker.onError(
                100, TimeUnit.MILLISECONDS,
                HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "error", HttpHeaders.EMPTY, ByteArray(0), null)
            )
        }

        assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
    }

    private fun circuitBreakerFromYaml(): CircuitBreaker {
        @Suppress("UNCHECKED_CAST")
        val ignored = ignoredExceptionNames().map { Class.forName(it) as Class<out Throwable> }.toTypedArray()
        val builder = CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(windowSize())
            .minimumNumberOfCalls(intProperty("minimumNumberOfCalls"))
            .failureRateThreshold(intProperty("failureRateThreshold").toFloat())
            .ignoreExceptions(*ignored)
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

    private fun ignoredExceptionNames(): List<String> =
        generateSequence(0) { it + 1 }
            .map { properties.getProperty("$INVENTORY_COMMAND.ignoreExceptions[$it]") }
            .takeWhile { it != null }
            .map { it!! }
            .toList()

    private fun conflict(body: String): HttpClientErrorException =
        HttpClientErrorException.create(HttpStatus.CONFLICT, "error", HttpHeaders.EMPTY, body.toByteArray(), Charsets.UTF_8)

    private fun clientError(status: HttpStatus): HttpClientErrorException =
        HttpClientErrorException.create(status, "error", HttpHeaders.EMPTY, ByteArray(0), null)

    companion object {
        private const val DEFAULT_CONFIG = "resilience4j.circuitbreaker.configs.default"
        private const val INVENTORY_COMMAND = "resilience4j.circuitbreaker.instances.inventory-command"
    }
}
