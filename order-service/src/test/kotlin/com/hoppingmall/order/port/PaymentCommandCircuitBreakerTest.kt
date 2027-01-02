package com.hoppingmall.order.port

import com.hoppingmall.order.grpc.GrpcPaymentCommandAdapter
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.cancelled
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.failure
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.noPayment
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.notCancellable
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.outcome
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.pending
import com.hoppingmall.payment.grpc.PaymentCommandServiceGrpc
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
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

@DisplayName("결제 취소 호출의 응답별 결과와 결제 명령 서킷 브레이커")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentCommandCircuitBreakerTest {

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
        .withUserConfiguration(PaymentServer::class.java, GrpcPaymentCommandAdapter::class.java)

    @Test
    fun 결제_진행_중과_취소할_수_없는_결제를_창_크기만큼_받아도_서킷은_무시_오류로_보아_성공으로도_실패로도_세지_않고_부른_쪽은_FAILED를_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize

            server(context).answers(pending())
            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }
            server(context).answers(notCancellable())
            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(ignored.map { it.javaClass }).isEqualTo(
                List(calls) { PaymentCancelPendingException::class.java } + List(calls) { PaymentNotCancellableException::class.java }
            )
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.record()).isEqualTo(BreakerRecord())
        }
    }

    @Test
    fun 결제_진행_중이_이어진_뒤에도_서킷이_닫혀_있어_다음_결제_취소를_보낸다() {
        contextRunner.run { context ->
            server(context).answers(pending())
            repeat(circuitBreaker(context).circuitBreakerConfig.slidingWindowSize) { cancelPayment(context) }

            server(context).answers(cancelled())

            assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.CANCELLED)
            assertThat(server(context).received).hasSize(1)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "INTERNAL, S001", "INTERNAL, C002", "INTERNAL, C003", "INTERNAL, ",
        "UNKNOWN, ", "UNIMPLEMENTED, ", "UNAVAILABLE, ", "DEADLINE_EXCEEDED, "
    )
    fun 답이_아닌_실패는_실패로_세어_서킷이_열리고_그_뒤로는_결제_취소를_보내지_않는다(code: Status.Code, errorCode: String?) {
        contextRunner.run { context -> assertOpensAfterFailures(context) { server(context).answers(failure(code, errorCode)) } }
    }

    @Test
    fun 결과가_정해지지_않은_답은_실패로_세어_서킷이_열린다() {
        contextRunner.run { context -> assertOpensAfterFailures(context) { server(context).answers(outcome {}) } }
    }

    @ParameterizedTest
    @EnumSource(
        Status.Code::class,
        names = ["INVALID_ARGUMENT", "NOT_FOUND", "UNAUTHENTICATED", "PERMISSION_DENIED", "FAILED_PRECONDITION", "ABORTED"]
    )
    fun 요청에_대한_답으로_온_상태는_무시_오류로_보아_세지_않고_부른_쪽은_FAILED를_받는다(code: Status.Code) {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            server(context).answers(failure(code))

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(ignored).hasSize(calls).hasOnlyElementsOfType(StatusRuntimeException::class.java)
            assertThat(circuitBreaker.record()).isEqualTo(BreakerRecord())
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(server(context).received).hasSize(calls)
        }
    }

    @Test
    fun 결제_없음은_NOT_FOUND로_돌려주고_서킷은_성공으로_센다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            server(context).answers(noPayment())

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.NOT_FOUND) }

            assertThat(circuitBreaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(succeeded = calls))
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
        }
    }

    @Test
    fun 결제_취소_성공은_CANCELLED로_돌려주고_서킷은_성공으로_센다() {
        contextRunner.run { context ->
            server(context).answers(cancelled())

            assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.CANCELLED)

            assertThat(circuitBreaker(context).metrics.numberOfSuccessfulCalls).isEqualTo(1)
        }
    }

    @Test
    fun 결제_명령_서킷은_기본_판정에_결제_취소의_두_거절만_더해_세지_않는다() {
        contextRunner.run { context ->
            val registry = context.getBean(CircuitBreakerRegistry::class.java)
            val ignored = registry.circuitBreaker(PAYMENT_COMMAND).circuitBreakerConfig.ignoreExceptionPredicate
            val ignoredByDefault = registry.circuitBreaker("name-not-in-application-yml").circuitBreakerConfig.ignoreExceptionPredicate

            Status.Code.entries.map { StatusRuntimeException(it.toStatus()) }.forEach {
                assertThat(ignored.test(it)).describedAs("%s", it.status.code).isEqualTo(ignoredByDefault.test(it))
            }
            listOf(PaymentCancelPendingException(), PaymentNotCancellableException("FAILED")).forEach {
                assertThat(ignored.test(it)).isTrue()
                assertThat(ignoredByDefault.test(it)).isFalse()
            }
            assertThat(ignored.test(RuntimeException("결제 취소 응답 없음"))).isFalse()
        }
    }

    @Test
    fun 결제_명령_서킷의_창과_임계값과_열림_대기는_기본_설정과_같다() {
        contextRunner.run { context ->
            val registry = context.getBean(CircuitBreakerRegistry::class.java)
            val config = registry.circuitBreaker(PAYMENT_COMMAND).circuitBreakerConfig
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

    private fun assertOpensAfterFailures(context: ApplicationContext, fail: () -> Unit) {
        val circuitBreaker = circuitBreaker(context)
        val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
        fail()

        repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

        assertThat(circuitBreaker.metrics.numberOfFailedCalls).isEqualTo(calls)
        assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
        assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED)
        assertThat(server(context).received).hasSize(calls)
    }

    private fun cancelPayment(context: ApplicationContext): PaymentCancellationResult =
        context.getBean(PaymentCommandPort::class.java).cancelPayment(ORDER_ID)

    private fun circuitBreaker(context: ApplicationContext): CircuitBreaker =
        context.getBean(CircuitBreakerRegistry::class.java).circuitBreaker(PAYMENT_COMMAND)

    private fun ignoredErrors(circuitBreaker: CircuitBreaker): List<Throwable> {
        val seen = CopyOnWriteArrayList<Throwable>()
        circuitBreaker.eventPublisher.onIgnoredError { seen.add(it.throwable) }
        return seen
    }

    private fun server(context: ApplicationContext): PaymentCancelAnswerServer =
        context.getBean(PaymentCancelAnswerServer::class.java)

    @Configuration(proxyBeanMethods = false)
    class PaymentServer {
        @Bean
        fun paymentCancelAnswerServer(): PaymentCancelAnswerServer = PaymentCancelAnswerServer()

        @Bean
        fun paymentCommandStub(server: PaymentCancelAnswerServer): PaymentCommandServiceGrpc.PaymentCommandServiceBlockingStub = server.stub
    }

    companion object {
        private const val PAYMENT_COMMAND = "payment-command"
        private const val ORDER_ID = 10L
    }
}
