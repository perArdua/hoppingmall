package com.hoppingmall.payment.port

import com.hoppingmall.order.grpc.OrderCommandServiceGrpc
import com.hoppingmall.payment.grpc.GrpcOrderCommandAdapter
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.closed
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.failure
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.noOrder
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.notClosable
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.outcome
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.refundIncomplete
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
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
import java.util.concurrent.CopyOnWriteArrayList

@DisplayName("주문 취소 호출의 응답별 결과와 주문 명령 서킷 브레이커")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderCommandCircuitBreakerTest {

    private val withoutOsEnvironment = ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
        context.environment.propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
    }

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(withoutOsEnvironment)
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(
            AutoConfigurations.of(
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java
            )
        )
        .withUserConfiguration(OrderServer::class.java, GrpcOrderCommandAdapter::class.java)

    enum class Refusal(val answer: CloseAnswer, val exception: Class<out Throwable>) {
        NO_ORDER(noOrder(), OrderToCloseNotFoundException::class.java),
        REFUND_INCOMPLETE(refundIncomplete(), OrderRefundIncompleteException::class.java),
        NOT_CLOSABLE(notClosable(), OrderNotClosableException::class.java)
    }

    @Test
    fun 주문_명령_포트는_서킷_브레이커가_걸린_어댑터_프록시다() {
        contextRunner.run { context ->
            val port = context.getBean(OrderCommandPort::class.java)

            assertThat(AopUtils.isAopProxy(port)).isTrue()
            assertThat(AopUtils.getTargetClass(port)).isEqualTo(GrpcOrderCommandAdapter::class.java)
        }
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 닫지_않았다는_답을_창_크기만큼_받아도_서킷은_무시_오류로_보아_성공으로도_실패로도_세지_않고_부른_쪽은_포트_예외를_받는다(refusal: Refusal) {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            server(context).answers(refusal.answer)

            repeat(calls) { assertThatThrownBy { cancelOrder(context) }.isExactlyInstanceOf(refusal.exception) }

            assertThat(ignored).hasSize(calls).allSatisfy { assertThat(it).isExactlyInstanceOf(refusal.exception) }
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.record()).isEqualTo(BreakerRecord())
            assertThat(server(context).received).hasSize(calls)
        }
    }

    @Test
    fun 전체_환불_미완료가_이어진_뒤에도_서킷이_닫혀_있어_다른_주문의_취소를_보낸다() {
        contextRunner.run { context ->
            server(context).answers(refundIncomplete())
            repeat(circuitBreaker(context).circuitBreakerConfig.slidingWindowSize) { runCatching { cancelOrder(context) } }

            server(context).answers(closed())

            assertThat(cancelOrder(context)).isTrue()
            assertThat(server(context).received).hasSize(1)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "INTERNAL, S001", "INTERNAL, C002", "INTERNAL, C003", "INTERNAL, ",
        "UNKNOWN, ", "UNIMPLEMENTED, ", "UNAVAILABLE, ", "DEADLINE_EXCEEDED, ", "CANCELLED, "
    )
    fun 답이_아닌_실패는_실패로_세어_서킷이_열리고_그_뒤로는_주문_취소를_보내지_않는다(code: Status.Code, errorCode: String?) {
        contextRunner.run { context ->
            assertOpensAfterFailures(context, failure(code, errorCode), StatusRuntimeException::class.java)
        }
    }

    @Test
    fun 결과가_정해지지_않은_답은_실패로_세어_서킷이_열린다() {
        contextRunner.run { context -> assertOpensAfterFailures(context, outcome {}, RuntimeException::class.java) }
    }

    @ParameterizedTest
    @EnumSource(
        Status.Code::class,
        names = ["INVALID_ARGUMENT", "NOT_FOUND", "UNAUTHENTICATED", "PERMISSION_DENIED", "FAILED_PRECONDITION", "ABORTED"]
    )
    fun 요청에_대한_답으로_온_상태는_무시_오류로_보아_세지_않고_부른_쪽은_받은_상태를_그대로_받는다(code: Status.Code) {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            server(context).answers(failure(code))

            repeat(calls) {
                assertThatThrownBy { cancelOrder(context) }.isInstanceOfSatisfying(StatusRuntimeException::class.java) {
                    assertThat(it.status.code).isEqualTo(code)
                }
            }

            assertThat(ignored).hasSize(calls).hasOnlyElementsOfType(StatusRuntimeException::class.java)
            assertThat(circuitBreaker.record()).isEqualTo(BreakerRecord())
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(server(context).received).hasSize(calls)
        }
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun 주문_취소_성공은_true를_돌려주고_서킷은_성공으로_센다(already: Boolean) {
        contextRunner.run { context ->
            server(context).answers(closed(already))

            assertThat(cancelOrder(context)).isTrue()

            assertThat(circuitBreaker(context).record().copy(slow = 0)).isEqualTo(BreakerRecord(succeeded = 1))
        }
    }

    @Test
    fun 주문_명령_서킷은_기본_판정에_주문_닫기의_세_거절만_더해_세지_않는다() {
        contextRunner.run { context ->
            val registry = context.getBean(CircuitBreakerRegistry::class.java)
            val ignored = registry.circuitBreaker(ORDER_COMMAND).circuitBreakerConfig.ignoreExceptionPredicate
            val ignoredByDefault = registry.circuitBreaker("name-not-in-application-yml").circuitBreakerConfig.ignoreExceptionPredicate

            Status.Code.entries.map { StatusRuntimeException(it.toStatus()) }.forEach {
                assertThat(ignored.test(it)).describedAs("%s", it.status.code).isEqualTo(ignoredByDefault.test(it))
            }
            listOf(
                OrderToCloseNotFoundException(ORDER_ID),
                OrderRefundIncompleteException(ORDER_ID),
                OrderNotClosableException(ORDER_ID, "CANCEL_FAILED")
            ).forEach {
                assertThat(ignored.test(it)).isTrue()
                assertThat(ignoredByDefault.test(it)).isFalse()
            }
            assertThat(ignored.test(RuntimeException("주문 닫기 응답 없음"))).isFalse()
        }
    }

    @Test
    fun 주문_명령_서킷의_창과_임계값과_열림_대기는_기본_설정과_같다() {
        contextRunner.run { context ->
            val registry = context.getBean(CircuitBreakerRegistry::class.java)
            val config = registry.circuitBreaker(ORDER_COMMAND).circuitBreakerConfig
            val default = registry.circuitBreaker("name-not-in-application-yml").circuitBreakerConfig

            assertThat(config.slidingWindowType).isEqualTo(default.slidingWindowType)
            assertThat(config.slidingWindowSize).isEqualTo(default.slidingWindowSize)
            assertThat(config.minimumNumberOfCalls).isEqualTo(default.minimumNumberOfCalls)
            assertThat(config.failureRateThreshold).isEqualTo(default.failureRateThreshold)
            assertThat(config.waitIntervalFunctionInOpenState.apply(1)).isEqualTo(default.waitIntervalFunctionInOpenState.apply(1))
            assertThat(config.permittedNumberOfCallsInHalfOpenState).isEqualTo(default.permittedNumberOfCallsInHalfOpenState)
            assertThat(config.slowCallDurationThreshold).isEqualTo(default.slowCallDurationThreshold)
            assertThat(config.slowCallRateThreshold).isEqualTo(default.slowCallRateThreshold)
            assertThat(config.isAutomaticTransitionFromOpenToHalfOpenEnabled)
                .isEqualTo(default.isAutomaticTransitionFromOpenToHalfOpenEnabled)
            assertThat(config.maxWaitDurationInHalfOpenState).isEqualTo(default.maxWaitDurationInHalfOpenState)
        }
    }

    private fun assertOpensAfterFailures(context: ApplicationContext, answer: CloseAnswer, thrown: Class<out Throwable>) {
        val circuitBreaker = circuitBreaker(context)
        val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
        server(context).answers(answer)

        repeat(calls) { assertThatThrownBy { cancelOrder(context) }.isExactlyInstanceOf(thrown) }

        assertThat(circuitBreaker.metrics.numberOfFailedCalls).isEqualTo(calls)
        assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
        assertThatThrownBy { cancelOrder(context) }.isInstanceOf(CallNotPermittedException::class.java)
        assertThat(server(context).received).hasSize(calls)
    }

    private fun cancelOrder(context: ApplicationContext): Boolean =
        context.getBean(OrderCommandPort::class.java).cancelOrder(ORDER_ID)

    private fun circuitBreaker(context: ApplicationContext): CircuitBreaker =
        context.getBean(CircuitBreakerRegistry::class.java).circuitBreaker(ORDER_COMMAND)

    private fun ignoredErrors(circuitBreaker: CircuitBreaker): List<Throwable> {
        val seen = CopyOnWriteArrayList<Throwable>()
        circuitBreaker.eventPublisher.onIgnoredError { seen.add(it.throwable) }
        return seen
    }

    private fun server(context: ApplicationContext): OrderCloseAnswerServer =
        context.getBean(OrderCloseAnswerServer::class.java)

    @Configuration(proxyBeanMethods = false)
    class OrderServer {
        @Bean
        fun orderCloseAnswerServer(): OrderCloseAnswerServer = OrderCloseAnswerServer()

        @Bean
        fun orderCommandStub(server: OrderCloseAnswerServer): OrderCommandServiceGrpc.OrderCommandServiceBlockingStub = server.stub
    }

    companion object {
        private const val ORDER_COMMAND = "order-command"
        private const val ORDER_ID = 10L
    }
}
