package com.hoppingmall.payment.grpc

import com.hoppingmall.mall.membership.grpc.EarningRateResponse
import com.hoppingmall.mall.membership.grpc.MembershipQueryServiceGrpc
import com.hoppingmall.mall.membership.grpc.UserIdRequest
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.payment.port.exception.OrderItemQueryFailedException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("gRPC 조회 서킷 브레이커가 실패로 세는 응답과 세지 않는 응답")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcQueryCircuitBreakerStatusTest {

    private val membershipQueryAdapter: GrpcMembershipQueryAdapter = context.getBean(GrpcMembershipQueryAdapter::class.java)
    private val orderQueryAdapter: GrpcOrderQueryAdapter = context.getBean(GrpcOrderQueryAdapter::class.java)
    private val membershipService: FakeMembershipQueryService = context.getBean(FakeMembershipQueryService::class.java)
    private val orderService: FakeOrderQueryService = context.getBean(FakeOrderQueryService::class.java)
    private val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    @BeforeEach
    fun setUp() {
        membershipService.reset()
        orderService.reset()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["INVALID_ARGUMENT", "NOT_FOUND", "ALREADY_EXISTS", "PERMISSION_DENIED", "FAILED_PRECONDITION", "ABORTED", "OUT_OF_RANGE", "UNAUTHENTICATED"]
    )
    fun 적립률_조회가_요청에_대한_답으로_끝나면_기본_적립률을_돌려주고_서킷은_실패로_세지_않는다(code: Status.Code) {
        membershipService.failure = code.toStatus()

        repeat(10) { assertThat(membershipQueryAdapter.getPointEarningRate(USER_ID)).isEqualByComparingTo(DEFAULT_RATE) }

        assertThat(membershipService.calls.get()).isEqualTo(10)
        assertThat(membershipQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(membershipQuery().metrics.numberOfFailedCalls).isZero()
        assertThat(membershipQuery().metrics.numberOfSuccessfulCalls).isZero()
        membershipService.failure = null
        assertThat(membershipQueryAdapter.getPointEarningRate(USER_ID)).isEqualByComparingTo(GRADE_RATE)
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["CANCELLED", "UNKNOWN", "RESOURCE_EXHAUSTED", "UNIMPLEMENTED", "INTERNAL", "DATA_LOSS"]
    )
    fun 적립률_조회가_대상_서비스의_실패로_끝나면_한_번씩_실패로_세어_다섯_번째에_서킷이_열리고_그_뒤로는_보내지_않는다(code: Status.Code) {
        membershipService.failure = code.toStatus()

        repeat(4) { assertThat(membershipQueryAdapter.getPointEarningRate(USER_ID)).isEqualByComparingTo(DEFAULT_RATE) }
        assertThat(membershipQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(membershipQuery().metrics.numberOfFailedCalls).isEqualTo(4)

        assertThat(membershipQueryAdapter.getPointEarningRate(USER_ID)).isEqualByComparingTo(DEFAULT_RATE)
        assertThat(membershipQuery().state).isEqualTo(CircuitBreaker.State.OPEN)

        assertThat(membershipQueryAdapter.getPointEarningRate(USER_ID)).isEqualByComparingTo(DEFAULT_RATE)
        assertThat(membershipService.calls.get()).isEqualTo(5)
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code::class, names = ["UNAVAILABLE", "DEADLINE_EXCEEDED"])
    fun 적립률_조회의_일시_장애는_다시_부른_횟수만큼_실패로_센다(code: Status.Code) {
        membershipService.failure = code.toStatus()

        assertThat(membershipQueryAdapter.getPointEarningRate(USER_ID)).isEqualByComparingTo(DEFAULT_RATE)

        assertThat(membershipService.calls.get()).isEqualTo(3)
        assertThat(membershipQuery().metrics.numberOfFailedCalls).isEqualTo(3)
        assertThat(membershipQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["INVALID_ARGUMENT", "NOT_FOUND", "ALREADY_EXISTS", "PERMISSION_DENIED", "FAILED_PRECONDITION", "ABORTED", "OUT_OF_RANGE", "UNAUTHENTICATED"]
    )
    fun 주문_항목_조회가_요청에_대한_답으로_끝나면_조회_실패_예외를_던지되_서킷은_실패로_세지_않는다(code: Status.Code) {
        orderService.failure = code.toStatus()

        repeat(10) { assertOrderItemQueryFails(code) }

        assertThat(orderService.calls.get()).isEqualTo(10)
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(orderQuery().metrics.numberOfFailedCalls).isZero()
        assertThat(orderQuery().metrics.numberOfSuccessfulCalls).isZero()
        orderService.failure = null
        assertThat(orderQueryAdapter.findOrderItemsByOrderId(ORDER_ID).map { it.productId }).containsExactly(PRODUCT_ID)
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["CANCELLED", "UNKNOWN", "RESOURCE_EXHAUSTED", "UNIMPLEMENTED", "INTERNAL", "DATA_LOSS"]
    )
    fun 주문_항목_조회가_대상_서비스의_실패로_끝나면_한_번씩_실패로_세어_다섯_번째에_서킷이_열리고_그_뒤로는_보내지_않는다(code: Status.Code) {
        orderService.failure = code.toStatus()

        repeat(4) { assertOrderItemQueryFails(code) }
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(orderQuery().metrics.numberOfFailedCalls).isEqualTo(4)

        assertOrderItemQueryFails(code)
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.OPEN)

        val blocked = catchThrowable { orderQueryAdapter.findOrderItemsByOrderId(ORDER_ID) }
        assertThat(blocked).isInstanceOf(OrderItemQueryFailedException::class.java)
        assertThat(blocked.cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(orderService.calls.get()).isEqualTo(5)
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code::class, names = ["UNAVAILABLE", "DEADLINE_EXCEEDED"])
    fun 주문_항목_조회의_일시_장애는_다시_부른_횟수만큼_실패로_센다(code: Status.Code) {
        orderService.failure = code.toStatus()

        assertOrderItemQueryFails(code)

        assertThat(orderService.calls.get()).isEqualTo(3)
        assertThat(orderQuery().metrics.numberOfFailedCalls).isEqualTo(3)
        assertThat(orderQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
    }

    @Test
    fun 설정에_이름이_없는_서킷도_요청에_대한_답은_세지_않고_대상_서비스의_실패는_센다() {
        val breaker = circuitBreakerRegistry.circuitBreaker("name-not-in-application-yml")

        repeat(10) { breaker.onError(0, TimeUnit.NANOSECONDS, StatusRuntimeException(Status.NOT_FOUND)) }
        assertThat(breaker.metrics.numberOfFailedCalls).isZero()
        assertThat(breaker.metrics.numberOfBufferedCalls).isZero()

        breaker.onError(0, TimeUnit.NANOSECONDS, StatusRuntimeException(Status.UNAVAILABLE))
        assertThat(breaker.metrics.numberOfFailedCalls).isEqualTo(1)
    }

    private fun assertOrderItemQueryFails(code: Status.Code) {
        val thrown = catchThrowable { orderQueryAdapter.findOrderItemsByOrderId(ORDER_ID) }
        assertThat(thrown).isInstanceOf(OrderItemQueryFailedException::class.java)
        assertThat(thrown.cause).isInstanceOfSatisfying(StatusRuntimeException::class.java) {
            assertThat(it.status.code).isEqualTo(code)
        }
    }

    private fun membershipQuery(): CircuitBreaker = circuitBreakerRegistry.circuitBreaker("membership-query")

    private fun orderQuery(): CircuitBreaker = circuitBreakerRegistry.circuitBreaker("order-query")

    class FakeMembershipQueryService : MembershipQueryServiceGrpc.MembershipQueryServiceImplBase() {
        val calls = AtomicInteger()

        @Volatile
        var failure: Status? = null

        fun reset() {
            calls.set(0)
            failure = null
        }

        override fun getPointEarningRate(request: UserIdRequest, responseObserver: StreamObserver<EarningRateResponse>) {
            calls.incrementAndGet()
            val failed = failure
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(EarningRateResponse.newBuilder().setEarningRate(GRADE_RATE.toPlainString()).build())
            responseObserver.onCompleted()
        }
    }

    class FakeOrderQueryService : OrderQueryServiceGrpc.OrderQueryServiceImplBase() {
        val calls = AtomicInteger()

        @Volatile
        var failure: Status? = null

        fun reset() {
            calls.set(0)
            failure = null
        }

        override fun findOrderItemsByOrderId(request: OrderIdRequest, responseObserver: StreamObserver<OrderItemListResponse>) {
            calls.incrementAndGet()
            val failed = failure
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(
                OrderItemListResponse.newBuilder()
                    .addItems(
                        OrderItemResponse.newBuilder()
                            .setId(1L)
                            .setOrderId(request.orderId)
                            .setProductId(PRODUCT_ID)
                            .setQuantity(2)
                            .setTotalPrice("20000.00")
                            .build()
                    )
                    .build()
            )
            responseObserver.onCompleted()
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
    @Import(GrpcRetryConfig::class)
    class TestConfig {
        private val serverName = InProcessServerBuilder.generateName()

        @Bean
        fun fakeMembershipQueryService(): FakeMembershipQueryService = FakeMembershipQueryService()

        @Bean
        fun fakeOrderQueryService(): FakeOrderQueryService = FakeOrderQueryService()

        @Bean(destroyMethod = "shutdownNow")
        fun inProcessServer(membershipService: FakeMembershipQueryService, orderService: FakeOrderQueryService): Server =
            InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(membershipService)
                .addService(orderService)
                .build()
                .start()

        @Bean(destroyMethod = "shutdownNow")
        fun inProcessChannel(server: Server): ManagedChannel =
            InProcessChannelBuilder.forName(serverName).directExecutor().build()

        @Bean
        fun grpcMembershipQueryAdapter(channel: ManagedChannel): GrpcMembershipQueryAdapter =
            GrpcMembershipQueryAdapter(MembershipQueryServiceGrpc.newBlockingStub(channel))

        @Bean
        fun grpcOrderQueryAdapter(channel: ManagedChannel): GrpcOrderQueryAdapter =
            GrpcOrderQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))
    }

    companion object {
        private lateinit var context: ConfigurableApplicationContext

        @JvmStatic
        @BeforeAll
        fun startContext() {
            context = SpringApplicationBuilder(TestConfig::class.java).web(WebApplicationType.NONE).run()
        }

        @JvmStatic
        @AfterAll
        fun closeContext() {
            context.close()
        }

        private const val USER_ID = 3L
        private const val ORDER_ID = 7L
        private const val PRODUCT_ID = 100L
        private val DEFAULT_RATE = BigDecimal("0.01")
        private val GRADE_RATE = BigDecimal("0.05")
    }
}
