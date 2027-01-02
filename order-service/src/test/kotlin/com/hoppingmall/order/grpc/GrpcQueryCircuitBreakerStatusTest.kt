package com.hoppingmall.order.grpc

import com.hoppingmall.order.port.PaymentQueryUnavailableException
import com.hoppingmall.order.port.ProductQueryUnavailableException
import com.hoppingmall.payment.grpc.PaymentIdRequest
import com.hoppingmall.payment.grpc.PaymentOrderIdRequest
import com.hoppingmall.payment.grpc.PaymentQueryServiceGrpc
import com.hoppingmall.payment.grpc.PaymentResponse
import com.hoppingmall.payment.grpc.PaymentStatusResponse
import com.hoppingmall.product.grpc.ProductIdRequest
import com.hoppingmall.product.grpc.ProductIdsRequest
import com.hoppingmall.product.grpc.ProductListResponse
import com.hoppingmall.product.grpc.ProductQueryServiceGrpc
import com.hoppingmall.product.grpc.ProductResponse
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerMetricsAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("gRPC 조회 서킷 브레이커가 실패로 세는 응답과 세지 않는 응답")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcQueryCircuitBreakerStatusTest {

    private val productQueryAdapter: GrpcProductQueryAdapter = context.getBean(GrpcProductQueryAdapter::class.java)
    private val paymentQueryAdapter: GrpcPaymentQueryAdapter = context.getBean(GrpcPaymentQueryAdapter::class.java)
    private val productService: FakeProductQueryService = context.getBean(FakeProductQueryService::class.java)
    private val paymentService: FakePaymentQueryService = context.getBean(FakePaymentQueryService::class.java)
    private val circuitBreakerRegistry: CircuitBreakerRegistry = context.getBean(CircuitBreakerRegistry::class.java)
    private val meterRegistry: MeterRegistry = context.getBean(MeterRegistry::class.java)

    @BeforeEach
    fun setUp() {
        productService.reset()
        paymentService.reset()
        circuitBreakerRegistry.allCircuitBreakers.forEach { it.reset() }
    }

    @Test
    fun 없는_상품_조회가_다섯_번_이어져도_서킷이_열리지_않아_있는_상품이_조회된다() {
        repeat(5) { assertThat(productQueryAdapter.findProductById(MISSING_PRODUCT_ID)).isNull() }

        assertThat(productQueryAdapter.findProductById(PRODUCT_ID)!!.id).isEqualTo(PRODUCT_ID)
        assertThat(productQueryAdapter.findProductsByIds(listOf(PRODUCT_ID)).map { it.id }).containsExactly(PRODUCT_ID)
        assertThat(productQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(productQuery().metrics.numberOfFailedCalls).isZero()
        assertThat(productQuery().metrics.numberOfSuccessfulCalls).isEqualTo(2)
    }

    @Test
    fun 없는_상품_조회는_서킷_지표에서_실패가_아니라_무시한_호출로_잡힌다() {
        val ignoredBefore = productQueryCalls("ignored")
        val failedBefore = productQueryCalls("failed")

        repeat(5) { productQueryAdapter.findProductById(MISSING_PRODUCT_ID) }

        assertThat(productQueryCalls("ignored") - ignoredBefore).isEqualTo(5)
        assertThat(productQueryCalls("failed") - failedBefore).isZero()
    }

    @Test
    fun 결제_없음은_어댑터가_값으로_바꿔_돌려주므로_서킷이_성공으로_센다() {
        paymentService.failure = Status.NOT_FOUND

        repeat(2) {
            assertThat(paymentQueryAdapter.findByOrderId(ORDER_ID)).isNull()
            assertThat(paymentQueryAdapter.findByOrderIdOrThrowIfUnavailable(ORDER_ID)).isNull()
            assertThat(paymentQueryAdapter.findById(PAYMENT_ID)).isNull()
        }

        assertThat(paymentQuery().metrics.numberOfFailedCalls).isZero()
        assertThat(paymentQuery().metrics.numberOfSuccessfulCalls).isEqualTo(6)
        assertThat(paymentQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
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

        val blocked = catchThrowable { query.call(this) }
        assertThat(blocked).isInstanceOf(query.unavailable)
        assertThat(blocked.cause).isInstanceOf(CallNotPermittedException::class.java)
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
    fun 한_상품의_조회가_기한을_넘기면_두_번째_요청에서_서킷이_열려_멀쩡한_다른_상품의_조회도_보내지_않고_거절된다() {
        productService.timedOutProductId = SLOW_PRODUCT_ID

        assertThat(catchThrowable { productQueryAdapter.findProductById(SLOW_PRODUCT_ID) }.cause)
            .isInstanceOf(StatusRuntimeException::class.java)
        assertThat(productQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
        assertThat(productQueryAdapter.findProductById(PRODUCT_ID)!!.id).isEqualTo(PRODUCT_ID)

        assertThat(catchThrowable { productQueryAdapter.findProductById(SLOW_PRODUCT_ID) })
            .isInstanceOf(ProductQueryUnavailableException::class.java)
        assertThat(productQuery().state).isEqualTo(CircuitBreaker.State.OPEN)

        val servedBefore = productService.calls.get()
        val single = catchThrowable { productQueryAdapter.findProductById(PRODUCT_ID) }
        val list = catchThrowable { productQueryAdapter.findProductsByIds(listOf(PRODUCT_ID)) }

        assertThat(single).isInstanceOf(ProductQueryUnavailableException::class.java)
        assertThat(single.cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(list).isInstanceOf(ProductQueryUnavailableException::class.java)
        assertThat(list.cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(productService.calls.get()).isEqualTo(servedBefore)
    }

    @Test
    fun 반쯤_열린_서킷에서_없는_상품_조회는_확인_호출로_세지_않고_있는_상품_조회_세_번이_서킷을_닫는다() {
        productQuery().transitionToOpenState()
        productQuery().transitionToHalfOpenState()

        repeat(10) { assertThat(productQueryAdapter.findProductById(MISSING_PRODUCT_ID)).isNull() }
        assertThat(productQuery().state).isEqualTo(CircuitBreaker.State.HALF_OPEN)

        repeat(3) { assertThat(productQueryAdapter.findProductById(PRODUCT_ID)).isNotNull() }
        assertThat(productQuery().state).isEqualTo(CircuitBreaker.State.CLOSED)
    }

    @Test
    fun 반쯤_열린_서킷에서_대상_서비스의_실패_세_번은_서킷을_다시_연다() {
        productQuery().transitionToOpenState()
        productQuery().transitionToHalfOpenState()
        productService.failure = Status.UNKNOWN

        repeat(3) { assertCallerSees(Query.FIND_PRODUCT_BY_ID, Status.Code.UNKNOWN) }

        assertThat(productQuery().state).isEqualTo(CircuitBreaker.State.OPEN)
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
        if (code == Status.Code.NOT_FOUND && query.notFoundIsAbsent) {
            assertThat(query.call(this)).isNull()
            return
        }
        val thrown = catchThrowable { query.call(this) }
        assertThat(thrown).isInstanceOf(query.unavailable)
        assertThat(thrown.cause).isInstanceOfSatisfying(StatusRuntimeException::class.java) {
            assertThat(it.status.code).isEqualTo(code)
        }
    }

    private fun answerWith(code: Status.Code) {
        productService.failure = code.toStatus()
        paymentService.failure = code.toStatus()
    }

    private fun served(query: Query): Int =
        if (query.breaker == PRODUCT_QUERY) productService.calls.get() else paymentService.calls.get()

    private fun productQuery(): CircuitBreaker = circuitBreakerRegistry.circuitBreaker(PRODUCT_QUERY)

    private fun paymentQuery(): CircuitBreaker = circuitBreakerRegistry.circuitBreaker(PAYMENT_QUERY)

    private fun productQueryCalls(kind: String): Long =
        meterRegistry.find("resilience4j.circuitbreaker.calls").tags("name", PRODUCT_QUERY, "kind", kind).timer()?.count() ?: 0

    enum class Query(
        val breaker: String,
        val notFoundIsAbsent: Boolean,
        val unavailable: Class<out RuntimeException>,
        val call: (GrpcQueryCircuitBreakerStatusTest) -> Any?
    ) {
        FIND_PRODUCT_BY_ID(PRODUCT_QUERY, true, ProductQueryUnavailableException::class.java, { it.productQueryAdapter.findProductById(PRODUCT_ID) }),
        FIND_PRODUCTS_BY_IDS(PRODUCT_QUERY, false, ProductQueryUnavailableException::class.java, { it.productQueryAdapter.findProductsByIds(listOf(PRODUCT_ID)) }),
        FIND_PAYMENT_BY_ORDER_ID(PAYMENT_QUERY, true, PaymentQueryUnavailableException::class.java, { it.paymentQueryAdapter.findByOrderId(ORDER_ID) }),
        FIND_PAYMENT_BY_ORDER_ID_OR_THROW_IF_UNAVAILABLE(PAYMENT_QUERY, true, PaymentQueryUnavailableException::class.java, { it.paymentQueryAdapter.findByOrderIdOrThrowIfUnavailable(ORDER_ID) }),
        FIND_PAYMENT_BY_ID(PAYMENT_QUERY, true, PaymentQueryUnavailableException::class.java, { it.paymentQueryAdapter.findById(PAYMENT_ID) }),
        FIND_PAYMENT_STATUS_AFTER_RUNNING_CHANGE(PAYMENT_QUERY, true, PaymentQueryUnavailableException::class.java, { it.paymentQueryAdapter.findStatusAfterRunningChange(ORDER_ID) })
    }

    class FakeProductQueryService : ProductQueryServiceGrpc.ProductQueryServiceImplBase() {
        val calls = AtomicInteger()

        @Volatile
        var failure: Status? = null

        @Volatile
        var timedOutProductId: Long? = null

        fun reset() {
            calls.set(0)
            failure = null
            timedOutProductId = null
        }

        override fun findProductById(request: ProductIdRequest, responseObserver: StreamObserver<ProductResponse>) {
            calls.incrementAndGet()
            val failed = failure ?: Status.DEADLINE_EXCEEDED.takeIf { request.productId == timedOutProductId }
                ?: Status.NOT_FOUND.takeIf { request.productId != PRODUCT_ID }
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(product())
            responseObserver.onCompleted()
        }

        override fun findProductsByIds(request: ProductIdsRequest, responseObserver: StreamObserver<ProductListResponse>) {
            calls.incrementAndGet()
            val failed = failure
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(
                ProductListResponse.newBuilder()
                    .addAllProducts(request.productIdsList.filter { it == PRODUCT_ID }.map { product() })
                    .build()
            )
            responseObserver.onCompleted()
        }

        private fun product(): ProductResponse = ProductResponse.newBuilder()
            .setId(PRODUCT_ID)
            .setName("상품A")
            .setPrice("5000.00")
            .setSellerId(2L)
            .setStatus("AVAILABLE")
            .setStockQuantity(3)
            .build()
    }

    class FakePaymentQueryService : PaymentQueryServiceGrpc.PaymentQueryServiceImplBase() {
        val calls = AtomicInteger()

        @Volatile
        var failure: Status? = null

        fun reset() {
            calls.set(0)
            failure = null
        }

        override fun findPaymentByOrderId(request: PaymentOrderIdRequest, responseObserver: StreamObserver<PaymentResponse>) {
            reply(responseObserver, payment())
        }

        override fun findPaymentById(request: PaymentIdRequest, responseObserver: StreamObserver<PaymentResponse>) {
            reply(responseObserver, payment())
        }

        override fun findPaymentStatusAfterRunningChange(
            request: PaymentOrderIdRequest,
            responseObserver: StreamObserver<PaymentStatusResponse>
        ) {
            reply(responseObserver, PaymentStatusResponse.newBuilder().setStatus("SUCCESS").build())
        }

        private fun <T> reply(responseObserver: StreamObserver<T>, response: T) {
            calls.incrementAndGet()
            val failed = failure
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(response)
            responseObserver.onCompleted()
        }

        private fun payment(): PaymentResponse = PaymentResponse.newBuilder()
            .setId(PAYMENT_ID)
            .setOrderId(ORDER_ID)
            .setAmount("5000.00")
            .setPointAmount("0")
            .setStatus("SUCCESS")
            .build()
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(
        AopAutoConfiguration::class,
        CircuitBreakerAutoConfiguration::class,
        CircuitBreakerMetricsAutoConfiguration::class,
        RetryAutoConfiguration::class
    )
    class TestConfig {
        private val serverName = InProcessServerBuilder.generateName()

        @Bean
        fun fakeProductQueryService(): FakeProductQueryService = FakeProductQueryService()

        @Bean
        fun fakePaymentQueryService(): FakePaymentQueryService = FakePaymentQueryService()

        @Bean(destroyMethod = "shutdownNow")
        fun inProcessServer(productService: FakeProductQueryService, paymentService: FakePaymentQueryService): Server =
            InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(productService)
                .addService(paymentService)
                .build()
                .start()

        @Bean(destroyMethod = "shutdownNow")
        fun inProcessChannel(server: Server): ManagedChannel =
            InProcessChannelBuilder.forName(serverName).directExecutor().build()

        @Bean
        fun grpcProductQueryAdapter(channel: ManagedChannel): GrpcProductQueryAdapter =
            GrpcProductQueryAdapter(ProductQueryServiceGrpc.newBlockingStub(channel))

        @Bean
        fun grpcPaymentQueryAdapter(channel: ManagedChannel): GrpcPaymentQueryAdapter =
            GrpcPaymentQueryAdapter(PaymentQueryServiceGrpc.newBlockingStub(channel))

        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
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

        private const val PRODUCT_QUERY = "product-query"
        private const val PAYMENT_QUERY = "payment-query"
        private const val PRODUCT_ID = 1L
        private const val MISSING_PRODUCT_ID = 404L
        private const val SLOW_PRODUCT_ID = 2L
        private const val ORDER_ID = 10L
        private const val PAYMENT_ID = 20L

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
            Query.entries.flatMap { query -> REQUEST_ANSWER_CODES.map { Arguments.of(query, it) } }

        @JvmStatic
        fun calleeFailures(): List<Arguments> =
            Query.entries.flatMap { query -> CALLEE_FAILURE_CODES.map { Arguments.of(query, it) } } +
                TRANSIENT_CALLEE_FAILURE_CODES.map { Arguments.of(Query.FIND_PAYMENT_STATUS_AFTER_RUNNING_CHANGE, it) }

        @JvmStatic
        fun transientCalleeFailures(): List<Arguments> =
            listOf(Query.FIND_PRODUCT_BY_ID, Query.FIND_PAYMENT_BY_ORDER_ID)
                .flatMap { query -> TRANSIENT_CALLEE_FAILURE_CODES.map { Arguments.of(query, it) } }
    }
}
