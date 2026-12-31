package com.hoppingmall.order.port

import com.hoppingmall.idempotency.IdempotencyConflictException
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.grpc.GrpcInventoryCommandAdapter
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.budgetExceeded
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.busy
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.failure
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.keyConflict
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.soldOut
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.aop.support.AopUtils
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.StandardEnvironment
import org.springframework.test.util.ReflectionTestUtils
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
        .withConfiguration(AutoConfigurations.of(AopAutoConfiguration::class.java, CircuitBreakerAutoConfiguration::class.java))
        .withUserConfiguration(ProductServer::class.java, GrpcInventoryCommandAdapter::class.java, OrderStockReservation::class.java)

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
            assertThat(AopUtils.getTargetClass(held!!)).isEqualTo(GrpcInventoryCommandAdapter::class.java)
            assertThat(AopUtils.isAopProxy(reservation(context))).isFalse()
        }
    }

    @Test
    fun 재고_부족을_창_크기만큼_받으면_서킷은_호출마다_거절을_무시_오류로_보고_실패로_세지_않으며_호출자는_ORD007을_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            answer(context, soldOut())

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(OrderOutOfStockException::class.java)
            }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(InventorySoldOutException::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 혼잡을_창_크기만큼_받으면_서킷은_호출마다_거절을_무시_오류로_보고_실패로_세지_않으며_호출자는_ORD008을_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            answer(context, busy())

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(OrderBusyException::class.java)
            }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(InventoryBusyException::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_요청_키_충돌을_창_크기만큼_받으면_서킷은_호출마다_충돌을_무시_오류로_보고_실패로_세지_않으며_호출자는_IDEM002를_받는다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            answer(context, keyConflict())

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(IdempotencyConflictException::class.java)
            }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(ReservationKeyConflictException::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
        }
    }

    @Test
    fun 예산_초과를_창_크기만큼_받으면_서킷은_세지_않으며_호출자는_ORD008을_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            answer(context, budgetExceeded())

            repeat(circuitBreaker.circuitBreakerConfig.slidingWindowSize) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(OrderBusyException::class.java)
            }

            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.record()).isEqualTo(BreakerRecord())
        }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_저장_충돌은_서킷이_실패로_세고_호출자는_IDEM002를_받는다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        contextRunner.run { context ->
            listOf("C002", "C003").forEach { errorCode ->
                circuitBreaker(context).reset()
                answer(context, failure(Status.Code.INTERNAL, errorCode))

                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(IdempotencyConflictException::class.java)

                assertThat(circuitBreaker(context).record().failed).isEqualTo(1)
            }
        }
    }

    @Test
    fun 서버_오류_INTERNAL은_서킷이_실패로_세어_열리고_호출자는_받은_예외와_서킷_거절을_그대로_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
            answer(context, failure(Status.Code.INTERNAL, "C999"))

            repeat(calls) {
                assertThatThrownBy { reservation(context).reserveStock(ITEMS) }
                    .isInstanceOf(StatusRuntimeException::class.java)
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

    private fun answer(context: ApplicationContext, answer: (StreamObserver<BatchReserveStockResponse>) -> Unit) {
        context.getBean(ReserveAnswerServer::class.java).answers(answer)
    }

    @Configuration(proxyBeanMethods = false)
    class ProductServer {
        @Bean
        fun reserveAnswerServer(): ReserveAnswerServer = ReserveAnswerServer()

        @Bean
        fun inventoryCommandStub(server: ReserveAnswerServer): InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub = server.stub

        @Bean
        fun httpInventoryCommandAdapter(): HttpInventoryCommandAdapter = mock()
    }

    companion object {
        private val ITEMS = listOf(100L to 1)
    }
}
