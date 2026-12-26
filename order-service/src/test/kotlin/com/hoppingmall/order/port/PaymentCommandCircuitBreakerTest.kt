package com.hoppingmall.order.port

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
import org.junit.jupiter.params.provider.ValueSource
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
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.HttpClientErrorException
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
        .withPropertyValues("services.payment-service.url=$PAYMENT_URL")
        .withConfiguration(
            AutoConfigurations.of(
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java
            )
        )
        .withUserConfiguration(PaymentServer::class.java, HttpPaymentCommandAdapter::class.java)

    @Test
    fun 결제_명령_포트는_서킷_브레이커가_걸린_어댑터_프록시다() {
        contextRunner.run { context ->
            val port = context.getBean(PaymentCommandPort::class.java)

            assertThat(AopUtils.isAopProxy(port)).isTrue()
            assertThat(AopUtils.getTargetClass(port)).isEqualTo(HttpPaymentCommandAdapter::class.java)
        }
    }

    @Test
    fun 결제_진행_중_409를_창_크기만큼_받아도_서킷은_무시_오류로_보아_성공으로도_실패로도_세지_않고_부른_쪽은_FAILED를_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.CONFLICT, PAYMENT_CANCEL_IN_PROGRESS)

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(HttpClientErrorException.Conflict::class.java.name)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
            assertThat(circuitBreaker.metrics.numberOfSuccessfulCalls).isZero()
            server(context).verify()
        }
    }

    @Test
    fun 결제_진행_중_409가_이어진_뒤에도_서킷이_닫혀_있어_다음_결제_취소를_보낸다() {
        contextRunner.run { context ->
            val calls = circuitBreaker(context).circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.CONFLICT, PAYMENT_CANCEL_IN_PROGRESS)
            respondSuccess(context)

            repeat(calls) { cancelPayment(context) }

            assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.CANCELLED)
            server(context).verify()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["C002", "C003", "PAY010"])
    fun 다른_오류_코드의_409는_실패로_세어_서킷이_열리고_그_뒤로는_결제_취소를_보내지_않는다(code: String) {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
            respond(context, calls, HttpStatus.CONFLICT, code)

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isEqualTo(calls)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
            assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED)
            server(context).verify()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "conflict", "<html>conflict</html>", "{}", """{"code":null,"message":"오류"}"""])
    fun 오류_코드를_읽을_수_없는_409는_실패로_센다(body: String) {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
            server(context)
                .expect(ExpectedCount.times(calls), requestTo(CANCEL_URL))
                .andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.TEXT_PLAIN).body(body))

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isEqualTo(calls)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [401, 500, 503])
    fun 내부_토큰_거절과_서버_오류는_지금처럼_실패로_세어_서킷이_열린다(status: Int) {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.minimumNumberOfCalls
            respond(context, calls, HttpStatus.valueOf(status), "C999")

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isEqualTo(calls)
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.OPEN)
            assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED)
            server(context).verify()
        }
    }

    @Test
    fun 결제_없음_404는_지금처럼_NOT_FOUND로_돌려주고_서킷은_성공으로_센다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.NOT_FOUND, "PAY001")

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.NOT_FOUND) }

            assertThat(circuitBreaker.metrics.numberOfSuccessfulCalls).isEqualTo(calls)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            server(context).verify()
        }
    }

    @Test
    fun 요청_거절_400은_지금처럼_무시_오류로_보아_세지_않고_부른_쪽은_FAILED를_받는다() {
        contextRunner.run { context ->
            val circuitBreaker = circuitBreaker(context)
            val ignored = ignoredErrors(circuitBreaker)
            val calls = circuitBreaker.circuitBreakerConfig.slidingWindowSize
            respond(context, calls, HttpStatus.BAD_REQUEST, "PAY006")

            repeat(calls) { assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.FAILED) }

            assertThat(ignored.map { it.javaClass.name })
                .hasSize(calls)
                .containsOnly(HttpClientErrorException.BadRequest::class.java.name)
            assertThat(circuitBreaker.metrics.numberOfFailedCalls).isZero()
            assertThat(circuitBreaker.metrics.numberOfSuccessfulCalls).isZero()
            assertThat(circuitBreaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
            server(context).verify()
        }
    }

    @Test
    fun 결제_취소_성공은_CANCELLED로_돌려주고_서킷은_성공으로_센다() {
        contextRunner.run { context ->
            respondSuccess(context)

            assertThat(cancelPayment(context)).isEqualTo(PaymentCancellationResult.CANCELLED)

            assertThat(circuitBreaker(context).metrics.numberOfSuccessfulCalls).isEqualTo(1)
            server(context).verify()
        }
    }

    @Test
    fun 결제_명령_서킷은_404와_400을_세지_않는_기본_설정을_이어받고_판정_클래스만_결제_진행_중_409를_가리는_것으로_바뀐다() {
        contextRunner.run { context ->
            val registry = context.getBean(CircuitBreakerRegistry::class.java)
            val ignored = registry.circuitBreaker(PAYMENT_COMMAND).circuitBreakerConfig.ignoreExceptionPredicate
            val ignoredByDefault = registry.circuitBreaker("name-not-in-application-yml").circuitBreakerConfig.ignoreExceptionPredicate
            val answer = clientError(HttpStatus.CONFLICT, """{"code":"$PAYMENT_CANCEL_IN_PROGRESS"}""")
            val grpcNotFound = StatusRuntimeException(Status.NOT_FOUND)

            listOf(HttpStatus.NOT_FOUND, HttpStatus.BAD_REQUEST).forEach { status ->
                assertThat(ignored.test(clientError(status, ""))).describedAs("%s", status).isTrue()
                assertThat(ignoredByDefault.test(clientError(status, ""))).describedAs("%s", status).isTrue()
            }
            assertThat(ignored.test(answer)).isTrue()
            assertThat(ignoredByDefault.test(answer)).isFalse()
            assertThat(ignored.test(grpcNotFound)).isFalse()
            assertThat(ignoredByDefault.test(grpcNotFound)).isTrue()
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

    private fun cancelPayment(context: ApplicationContext): PaymentCancellationResult =
        context.getBean(PaymentCommandPort::class.java).cancelPayment(ORDER_ID)

    private fun circuitBreaker(context: ApplicationContext): CircuitBreaker =
        context.getBean(CircuitBreakerRegistry::class.java).circuitBreaker(PAYMENT_COMMAND)

    private fun ignoredErrors(circuitBreaker: CircuitBreaker): List<Throwable> {
        val seen = CopyOnWriteArrayList<Throwable>()
        circuitBreaker.eventPublisher.onIgnoredError { seen.add(it.throwable) }
        return seen
    }

    private fun clientError(status: HttpStatus, body: String): HttpClientErrorException =
        HttpClientErrorException.create(status, "", HttpHeaders(), body.toByteArray(), Charsets.UTF_8)

    private fun server(context: ApplicationContext) =
        context.getBean(MockServerRestTemplateCustomizer::class.java).server

    private fun respond(context: ApplicationContext, calls: Int, status: HttpStatus, code: String) {
        server(context)
            .expect(ExpectedCount.times(calls), requestTo(CANCEL_URL))
            .andExpect(method(HttpMethod.POST))
            .andRespond(
                withStatus(status)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""{"code":"$code","message":"오류","data":null}""")
            )
    }

    private fun respondSuccess(context: ApplicationContext) {
        server(context)
            .expect(ExpectedCount.once(), requestTo(CANCEL_URL))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess())
    }

    @Configuration(proxyBeanMethods = false)
    class PaymentServer {
        @Bean
        fun mockServerRestTemplateCustomizer(): MockServerRestTemplateCustomizer = MockServerRestTemplateCustomizer()

        @Bean
        fun restTemplateBuilder(customizer: MockServerRestTemplateCustomizer): RestTemplateBuilder =
            RestTemplateBuilder(customizer)
    }

    companion object {
        private const val PAYMENT_COMMAND = "payment-command"
        private const val PAYMENT_CANCEL_IN_PROGRESS = "PAY013"
        private const val ORDER_ID = 10L
        private const val PAYMENT_URL = "http://payment-service.test"
        private const val CANCEL_URL = "$PAYMENT_URL/internal/api/v1/payments/by-order/$ORDER_ID/cancel"
    }
}
