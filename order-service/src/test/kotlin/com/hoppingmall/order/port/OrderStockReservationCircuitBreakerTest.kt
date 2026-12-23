package com.hoppingmall.order.port

import com.hoppingmall.idempotency.IdempotencyConflictException
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.aop.support.AopUtils
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.web.client.MockServerRestTemplateCustomizer
import org.springframework.boot.web.client.RestTemplateBuilder
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import java.util.concurrent.CopyOnWriteArrayList

@DisplayName("주문 재고 예약의 거절 응답 해석과 재고 명령 서킷 브레이커")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderStockReservationCircuitBreakerTest {

    private val withoutOsEnvironment = ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
        context.environment.propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
    }

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(withoutOsEnvironment)
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withPropertyValues("services.product-service.url=$PRODUCT_URL")
        .withConfiguration(AutoConfigurations.of(AopAutoConfiguration::class.java, CircuitBreakerAutoConfiguration::class.java))
        .withUserConfiguration(ProductServer::class.java, HttpInventoryCommandAdapter::class.java, OrderStockReservation::class.java)

    @BeforeEach
    fun setUp() {
        IdempotencyRequestContext.clear()
    }

    @AfterEach
    fun tearDown() {
        IdempotencyRequestContext.clear()
    }

    @Test
    fun 예약_부품이_들고_있는_재고_포트는_서킷_브레이커가_걸린_어댑터_프록시이고_부품_자신은_프록시가_아니다() {
        contextRunner.run { context ->
            val held = ReflectionTestUtils.getField(reservation(context), "inventoryCommandPort")

            assertThat(held).isSameAs(context.getBean(InventoryCommandPort::class.java))
            assertThat(AopUtils.isAopProxy(held)).isTrue()
            assertThat(AopUtils.getTargetClass(held!!)).isEqualTo(HttpInventoryCommandAdapter::class.java)
            assertThat(AopUtils.isAopProxy(reservation(context))).isFalse()
        }
    }

    @Test
    fun 재고_부족_400을_창_크기만큼_받으면_서킷은_호출마다_400을_무시_오류로_보고_실패로_세지_않으며_호출자는_ORD007을_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.BAD_REQUEST, "INV002")

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(OrderOutOfStockException::class.java)
            }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(HttpClientErrorException.BadRequest::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 혼잡_429를_창_크기만큼_받으면_서킷은_호출마다_429를_무시_오류로_보고_실패로_세지_않으며_호출자는_ORD008을_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.TOO_MANY_REQUESTS, "INV005")

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(OrderBusyException::class.java)
            }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(HttpClientErrorException.TooManyRequests::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_요청_키_충돌_409를_창_크기만큼_받으면_서킷은_호출마다_409를_무시_오류로_보고_실패로_세지_않으며_호출자는_IDEM002를_받는다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.CONFLICT, "INV009")

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(IdempotencyConflictException::class.java)
            }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(HttpClientErrorException.Conflict::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 서버_오류_500은_서킷이_실패로_세어_열리고_호출자는_받은_예외와_서킷_거절을_그대로_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
            respond(context, calls, HttpStatus.INTERNAL_SERVER_ERROR, "C999")

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(HttpServerErrorException.InternalServerError::class.java)
            }

            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isEqualTo(calls)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
            assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                .isInstanceOf(CallNotPermittedException::class.java)
        }
    }

    private fun reservation(context: ApplicationContext): OrderStockReservation =
        context.getBean(OrderStockReservation::class.java)

    private fun circuitBreaker(context: ApplicationContext): CircuitBreaker =
        context.getBean(CircuitBreakerRegistry::class.java).circuitBreaker("inventory-command")

    private fun ignoredErrors(circuitBreaker: CircuitBreaker): List<Throwable> {
        val seen = CopyOnWriteArrayList<Throwable>()
        circuitBreaker.eventPublisher.onIgnoredError { seen.add(it.throwable) }
        return seen
    }

    private fun respond(context: ApplicationContext, calls: Int, status: HttpStatus, code: String) {
        context.getBean(MockServerRestTemplateCustomizer::class.java).server
            .expect(ExpectedCount.times(calls), requestTo("$PRODUCT_URL/internal/api/v1/inventory/batch-reserve"))
            .andRespond(
                withStatus(status)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""{"code":"$code","message":"오류","data":null}""")
            )
    }

    @Configuration(proxyBeanMethods = false)
    class ProductServer {
        @Bean
        fun mockServerRestTemplateCustomizer(): MockServerRestTemplateCustomizer = MockServerRestTemplateCustomizer()

        @Bean
        fun restTemplateBuilder(customizer: MockServerRestTemplateCustomizer): RestTemplateBuilder =
            RestTemplateBuilder(customizer)
    }

    companion object {
        private const val PRODUCT_URL = "http://product-service.test"
        private val ITEMS = listOf(100L to 1)
    }
}
