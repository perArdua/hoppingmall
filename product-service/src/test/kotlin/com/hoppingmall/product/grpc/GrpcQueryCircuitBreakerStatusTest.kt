package com.hoppingmall.product.grpc

import com.hoppingmall.order.grpc.CartAggregateResponse
import com.hoppingmall.order.grpc.CartAggregation
import com.hoppingmall.order.grpc.CartItemQueryServiceGrpc
import com.hoppingmall.order.grpc.DeliveredCheckRequest
import com.hoppingmall.order.grpc.DeliveredResponse
import com.hoppingmall.order.grpc.Empty
import com.hoppingmall.order.grpc.OrderIdRequest
import com.hoppingmall.order.grpc.OrderItemIdRequest
import com.hoppingmall.order.grpc.OrderItemListResponse
import com.hoppingmall.order.grpc.OrderItemResponse
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.product.review.exception.OrderQueryUnavailableException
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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("gRPC 조회 서킷 브레이커가 실패로 세는 응답과 세지 않는 응답")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcQueryCircuitBreakerStatusTest {

    private val orderQueryAdapter: GrpcOrderQueryAdapter = context.getBean(GrpcOrderQueryAdapter::class.java)
    private val cartItemQueryAdapter: GrpcCartItemQueryAdapter = context.getBean(GrpcCartItemQueryAdapter::class.java)
    private val orderItemQueryAdapter: GrpcOrderItemQueryAdapter = context.getBean(GrpcOrderItemQueryAdapter::class.java)
    private val orderService: FakeOrderQueryService = context.getBean(FakeOrderQueryService::class.java)
    private val cartService: FakeCartItemQueryService = context.getBean(FakeCartItemQueryService::class.java)
    private val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)

    @BeforeEach
    fun setUp() {
        orderService.reset()
        cartService.reset()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun 없는_주문_상품_조회가_다섯_번_이어져도_서킷이_열리지_않아_있는_주문_상품과_배송_완료가_조회된다() {
        repeat(5) { assertThat(orderQueryAdapter.findOrderItemById(MISSING_ORDER_ITEM_ID)).isNull() }

        assertThat(orderQueryAdapter.findOrderItemById(ORDER_ITEM_ID)!!.id).isEqualTo(ORDER_ITEM_ID)
        assertThat(orderQueryAdapter.isDelivered(ORDER_ID, BUYER_ID, ORDER_ITEM_ID)).isTrue()
        val breaker = circuitBreakerRegistry.circuitBreaker(ORDER_QUERY)
        assertThat(breaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(breaker.metrics.numberOfFailedCalls).isZero()
        assertThat(breaker.metrics.numberOfSuccessfulCalls).isEqualTo(2)
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("requestAnswers")
    fun 요청에_대한_답은_부른_쪽_결과는_그대로이고_서킷은_실패로_세지_않는다(query: Query, code: Status.Code) {
        answerWith(code)

        repeat(10) { assertCallerSees(query, code) }

        val breaker = circuitBreakerRegistry.circuitBreaker(query.breaker)
        assertThat(served(query)).isEqualTo(10)
        assertThat(breaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(breaker.metrics.numberOfFailedCalls).isZero()
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("calleeFailures")
    fun 대상_서비스의_실패는_한_번씩_실패로_세어_다섯_번째에_서킷이_열리고_그_뒤로는_보내지_않는다(query: Query, code: Status.Code) {
        answerWith(code)
        val breaker = circuitBreakerRegistry.circuitBreaker(query.breaker)

        repeat(4) { assertCallerSees(query, code) }
        assertThat(breaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(breaker.metrics.numberOfFailedCalls).isEqualTo(4)

        assertCallerSees(query, code)
        assertThat(breaker.state).isEqualTo(CircuitBreaker.State.OPEN)

        assertCallerSeesOpenCircuit(query)
        assertThat(served(query)).isEqualTo(5)
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("transientCalleeFailures")
    fun 일시_장애는_다시_부른_횟수만큼_실패로_센다(query: Query, code: Status.Code) {
        answerWith(code)

        assertCallerSees(query, code)

        val breaker = circuitBreakerRegistry.circuitBreaker(query.breaker)
        assertThat(served(query)).isEqualTo(3)
        assertThat(breaker.metrics.numberOfFailedCalls).isEqualTo(3)
        assertThat(breaker.state).isEqualTo(CircuitBreaker.State.CLOSED)
    }

    @Test
    fun 설정에_이름이_없는_서킷도_요청에_대한_답은_세지_않고_대상_서비스의_실패는_센다() {
        val breaker = circuitBreakerRegistry.circuitBreaker("name-not-in-application-yml")

        repeat(10) { breaker.onError(0, TimeUnit.NANOSECONDS, StatusRuntimeException(Status.NOT_FOUND)) }
        assertThat(breaker.metrics.numberOfFailedCalls).isZero()

        breaker.onError(0, TimeUnit.NANOSECONDS, StatusRuntimeException(Status.UNAVAILABLE))
        assertThat(breaker.metrics.numberOfFailedCalls).isEqualTo(1)
    }

    private fun assertCallerSees(query: Query, code: Status.Code) {
        val result = runCatching { query.call(this) }
        when {
            query == Query.AGGREGATE_CART_BY_PRODUCT -> assertThat(result.getOrThrow()).isEqualTo(emptyList<Any>())
            query == Query.FIND_ORDER_ITEMS_FOR_STATISTICS -> assertStatus(result.exceptionOrNull(), code)
            query == Query.FIND_ORDER_ITEM_BY_ID && code == Status.Code.NOT_FOUND -> assertThat(result.getOrThrow()).isNull()
            else -> {
                assertThat(result.exceptionOrNull()).isInstanceOf(OrderQueryUnavailableException::class.java)
                assertStatus(result.exceptionOrNull()?.cause, code)
            }
        }
    }

    private fun assertCallerSeesOpenCircuit(query: Query) {
        val result = runCatching { query.call(this) }
        when (query) {
            Query.AGGREGATE_CART_BY_PRODUCT -> assertThat(result.getOrThrow()).isEqualTo(emptyList<Any>())
            Query.FIND_ORDER_ITEMS_FOR_STATISTICS ->
                assertThat(result.exceptionOrNull()).isInstanceOf(CallNotPermittedException::class.java)
            else -> {
                assertThat(result.exceptionOrNull()).isInstanceOf(OrderQueryUnavailableException::class.java)
                assertThat(result.exceptionOrNull()?.cause).isInstanceOf(CallNotPermittedException::class.java)
            }
        }
    }

    private fun assertStatus(thrown: Throwable?, code: Status.Code) {
        assertThat(thrown).isInstanceOfSatisfying(StatusRuntimeException::class.java) {
            assertThat(it.status.code).isEqualTo(code)
        }
    }

    private fun answerWith(code: Status.Code) {
        orderService.failure = code.toStatus()
        cartService.failure = code.toStatus()
    }

    private fun served(query: Query): Int =
        if (query == Query.AGGREGATE_CART_BY_PRODUCT) cartService.calls.get() else orderService.calls.get()

    enum class Query(val breaker: String, val call: (GrpcQueryCircuitBreakerStatusTest) -> Any?) {
        IS_DELIVERED(ORDER_QUERY, { it.orderQueryAdapter.isDelivered(ORDER_ID, BUYER_ID, ORDER_ITEM_ID) }),
        FIND_ORDER_ITEM_BY_ID(ORDER_QUERY, { it.orderQueryAdapter.findOrderItemById(ORDER_ITEM_ID) }),
        FIND_ORDER_ITEMS_BY_ORDER_ID(ORDER_QUERY, { it.orderQueryAdapter.findOrderItemsByOrderId(ORDER_ID) }),
        AGGREGATE_CART_BY_PRODUCT("cart-query", { it.cartItemQueryAdapter.aggregateCartByProduct() }),
        FIND_ORDER_ITEMS_FOR_STATISTICS("order-item-query", { it.orderItemQueryAdapter.findByOrderId(ORDER_ID) })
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
            reply(responseObserver, failure) { OrderItemListResponse.newBuilder().addItems(orderItem()).build() }
        }

        override fun isDelivered(request: DeliveredCheckRequest, responseObserver: StreamObserver<DeliveredResponse>) {
            reply(responseObserver, failure) { DeliveredResponse.newBuilder().setDelivered(true).build() }
        }

        override fun findOrderItemById(request: OrderItemIdRequest, responseObserver: StreamObserver<OrderItemResponse>) {
            val failed = failure ?: Status.NOT_FOUND.takeIf { request.orderItemId != ORDER_ITEM_ID }
            reply(responseObserver, failed) { orderItem() }
        }

        private fun <T> reply(responseObserver: StreamObserver<T>, failed: Status?, response: () -> T) {
            calls.incrementAndGet()
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(response())
            responseObserver.onCompleted()
        }

        private fun orderItem(): OrderItemResponse = OrderItemResponse.newBuilder()
            .setId(ORDER_ITEM_ID)
            .setOrderId(ORDER_ID)
            .setSellerId(5L)
            .setProductId(100L)
            .setProductName("상품A")
            .setProductPrice("10000.00")
            .setQuantity(1)
            .setTotalPrice("10000.00")
            .setBuyerId(BUYER_ID)
            .build()
    }

    class FakeCartItemQueryService : CartItemQueryServiceGrpc.CartItemQueryServiceImplBase() {
        val calls = AtomicInteger()

        @Volatile
        var failure: Status? = null

        fun reset() {
            calls.set(0)
            failure = null
        }

        override fun aggregateCartByProduct(request: Empty, responseObserver: StreamObserver<CartAggregateResponse>) {
            calls.incrementAndGet()
            val failed = failure
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(
                CartAggregateResponse.newBuilder()
                    .addAggregations(CartAggregation.newBuilder().setProductId(100L).setBuyerCount(2L).build())
                    .build()
            )
            responseObserver.onCompleted()
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(AopAutoConfiguration::class, CircuitBreakerAutoConfiguration::class, RetryAutoConfiguration::class)
    @Import(QueryRetryConfig::class)
    class TestConfig {
        private val serverName = InProcessServerBuilder.generateName()

        @Bean
        fun fakeOrderQueryService(): FakeOrderQueryService = FakeOrderQueryService()

        @Bean
        fun fakeCartItemQueryService(): FakeCartItemQueryService = FakeCartItemQueryService()

        @Bean(destroyMethod = "shutdownNow")
        fun inProcessServer(orderService: FakeOrderQueryService, cartService: FakeCartItemQueryService): Server =
            InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(orderService)
                .addService(cartService)
                .build()
                .start()

        @Bean(destroyMethod = "shutdownNow")
        fun inProcessChannel(server: Server): ManagedChannel =
            InProcessChannelBuilder.forName(serverName).directExecutor().build()

        @Bean
        fun grpcOrderQueryAdapter(channel: ManagedChannel): GrpcOrderQueryAdapter =
            GrpcOrderQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))

        @Bean
        fun grpcCartItemQueryAdapter(channel: ManagedChannel): GrpcCartItemQueryAdapter =
            GrpcCartItemQueryAdapter(CartItemQueryServiceGrpc.newBlockingStub(channel))

        @Bean
        fun grpcOrderItemQueryAdapter(channel: ManagedChannel): GrpcOrderItemQueryAdapter =
            GrpcOrderItemQueryAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))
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

        private const val ORDER_QUERY = "order-query"
        private const val ORDER_ID = 7L
        private const val BUYER_ID = 3L
        private const val ORDER_ITEM_ID = 11L
        private const val MISSING_ORDER_ITEM_ID = 404L

        private val REQUEST_ANSWER_CODES = listOf(
            Status.Code.INVALID_ARGUMENT,
            Status.Code.NOT_FOUND,
            Status.Code.ALREADY_EXISTS,
            Status.Code.PERMISSION_DENIED,
            Status.Code.FAILED_PRECONDITION,
            Status.Code.ABORTED,
            Status.Code.OUT_OF_RANGE,
            Status.Code.UNAUTHENTICATED
        )

        private val CALLEE_FAILURE_CODES = listOf(
            Status.Code.CANCELLED,
            Status.Code.UNKNOWN,
            Status.Code.RESOURCE_EXHAUSTED,
            Status.Code.UNIMPLEMENTED,
            Status.Code.INTERNAL,
            Status.Code.DATA_LOSS
        )

        private val TRANSIENT_CALLEE_FAILURE_CODES = listOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)

        @JvmStatic
        fun requestAnswers(): List<Arguments> =
            Query.entries.flatMap { query -> REQUEST_ANSWER_CODES.map { query to it } }
                .filterNot { it == Query.IS_DELIVERED to Status.Code.NOT_FOUND }
                .map { (query, code) -> Arguments.of(query, code) }

        @JvmStatic
        fun calleeFailures(): List<Arguments> =
            Query.entries.flatMap { query -> CALLEE_FAILURE_CODES.map { Arguments.of(query, it) } }

        @JvmStatic
        fun transientCalleeFailures(): List<Arguments> =
            listOf(Query.FIND_ORDER_ITEM_BY_ID, Query.AGGREGATE_CART_BY_PRODUCT, Query.FIND_ORDER_ITEMS_FOR_STATISTICS)
                .flatMap { query -> TRANSIENT_CALLEE_FAILURE_CODES.map { Arguments.of(query, it) } }
    }
}
