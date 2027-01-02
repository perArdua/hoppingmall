package com.hoppingmall.product.product.service

import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.common.grpc.GrpcRetryConfig
import com.hoppingmall.product.grpc.GrpcSellerQueryAdapter
import com.hoppingmall.product.product.controller.ProductController
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.product.dto.request.ProductCreateRequest
import com.hoppingmall.product.product.exception.ProductException
import com.hoppingmall.product.product.exception.code.ProductErrorCode
import com.hoppingmall.user.grpc.SellerByUserIdRequest
import com.hoppingmall.user.grpc.SellerQueryServiceGrpc
import com.hoppingmall.user.grpc.SellerResponse
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import net.devh.boot.grpc.client.inject.GrpcClient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

@DisplayName("관리자가 상품 등록에 넣은 seller_id 확인")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ProductCreateByAdminSellerCheckTest {

    private val userService = FakeSellerQueryService()
    private val productCommandService = mock<ProductCommandService>()
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name).addService(userService).build().start()
        channel = InProcessChannelBuilder.forName(name).build()
    }

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
        server.shutdownNow()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun 승인된_판매자의_id면_그_판매자의_상품으로_등록한다() {
        userService.answer = { seller("APPROVED") }

        assertThat(create(ADMIN, sellerId = 20L)).isNull()

        val created = argumentCaptor<ProductCreateRequest>()
        verify(productCommandService).createProduct(created.capture())
        assertThat(created.firstValue.sellerId).isEqualTo(20L)
        assertThat(userService.asked).containsExactly(20L)
    }

    @ParameterizedTest
    @ValueSource(strings = ["PENDING", "REJECTED", ""])
    fun 승인되지_않은_판매자의_id면_거절하고_아무것도_만들지_않는다(approvalStatus: String) {
        userService.answer = { seller(approvalStatus) }

        assertRefused(ProductErrorCode.PRODUCT_SELLER_NOT_APPROVED)
        assertThat(userService.asked).hasSize(1)
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["NOT_FOUND", "INVALID_ARGUMENT"])
    fun 판매자가_아닌_id면_거절하고_아무것도_만들지_않는다(code: Status.Code) {
        userService.answer = { throw code.toStatus().asRuntimeException() }

        assertRefused(ProductErrorCode.PRODUCT_SELLER_NOT_APPROVED)
        assertThat(userService.asked).hasSize(1)
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["UNAVAILABLE", "INTERNAL", "UNAUTHENTICATED", "UNKNOWN", "DEADLINE_EXCEEDED"])
    fun 회원_서비스가_답하지_못하면_503으로_알리고_아무것도_만들지_않는다(code: Status.Code) {
        userService.answer = { throw code.toStatus().asRuntimeException() }

        assertRefused(ProductErrorCode.SELLER_QUERY_UNAVAILABLE)
        assertThat(ProductErrorCode.SELLER_QUERY_UNAVAILABLE.status.value()).isEqualTo(503)
    }

    @Test
    fun 회원_서비스가_끝내_답하지_않으면_재시도까지_더해도_게이트웨이가_끊기_전에_503으로_알린다() {
        userService.answer = { null }

        assertRefused(ProductErrorCode.SELLER_QUERY_UNAVAILABLE)
        assertThat(userService.asked).hasSize(3)
    }

    @Test
    fun 판매자인지는_회원_서비스에_묻는다() {
        val client = GrpcSellerQueryAdapter::class.java.declaredConstructors.single().parameters.single().getAnnotation(GrpcClient::class.java)

        assertThat(client.value).isEqualTo("user-service")
    }

    @Test
    fun 서킷이_열려_있으면_묻지_않고_503으로_알린다() {
        val thrown = create(ADMIN, sellerId = 20L) { it.circuitBreaker("seller-query").transitionToOpenState() }

        assertThat((thrown as ProductException).errorCode).isEqualTo(ProductErrorCode.SELLER_QUERY_UNAVAILABLE)
        assertThat(userService.asked).isEmpty()
        verify(productCommandService, never()).createProduct(any())
    }

    @Test
    fun 판매자가_자기_상품을_등록할_때는_회원_서비스에_묻지_않는다() {
        userService.answer = { throw Status.UNAVAILABLE.asRuntimeException() }

        assertThat(create(SELLER, sellerId = 20L)).isNull()

        val created = argumentCaptor<ProductCreateRequest>()
        verify(productCommandService).createProduct(created.capture())
        assertThat(created.firstValue.sellerId).isEqualTo(10L)
        assertThat(userService.asked).isEmpty()
    }

    private fun assertRefused(expected: ProductErrorCode) {
        val thrown = create(ADMIN, sellerId = 20L)

        assertThat(thrown).isInstanceOf(ProductException::class.java)
        assertThat((thrown as ProductException).errorCode).isEqualTo(expected)
        verify(productCommandService, never()).createProduct(any())
    }

    private fun create(requester: UserPrincipal, sellerId: Long?, before: (CircuitBreakerRegistry) -> Unit = {}): Throwable? {
        var thrown: Throwable? = null
        contextRunner.run { context ->
            before(context.getBean(CircuitBreakerRegistry::class.java))
            val controller = ProductController(
                mock(), productCommandService, mock(), context.getBean(ProductOwnershipPolicy::class.java), mock()
            )
            thrown = assertTimeoutPreemptively(LESS_THAN_GATEWAY_LIMIT) {
                catchThrowable { controller.createProduct(request(sellerId), requester) }
            }
        }
        return thrown
    }

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(
            AutoConfigurations.of(
                AopAutoConfiguration::class.java,
                CircuitBreakerAutoConfiguration::class.java,
                RetryAutoConfiguration::class.java
            )
        )
        .withUserConfiguration(GrpcRetryConfig::class.java)
        .withBean(ProductRepository::class.java, Supplier { mock<ProductRepository>() })
        .withBean(GrpcSellerQueryAdapter::class.java, Supplier { GrpcSellerQueryAdapter(SellerQueryServiceGrpc.newBlockingStub(channel)) })
        .withBean(ProductOwnershipPolicy::class.java)

    private fun request(sellerId: Long?) = ProductCreateRequest(
        sellerId = sellerId, categoryId = 1L, name = "상품", description = "설명", price = BigDecimal("1000")
    )

    private fun seller(approvalStatus: String): SellerResponse =
        SellerResponse.newBuilder().setId(3L).setUserId(20L).setApprovalStatus(approvalStatus).build()

    private class FakeSellerQueryService : SellerQueryServiceGrpc.SellerQueryServiceImplBase() {
        val asked = CopyOnWriteArrayList<Long>()

        @Volatile
        var answer: () -> SellerResponse? = { SellerResponse.getDefaultInstance() }

        override fun findSellerByUserId(request: SellerByUserIdRequest, observer: StreamObserver<SellerResponse>) {
            asked.add(request.userId)
            runCatching(answer)
                .onSuccess {
                    if (it == null) return
                    observer.onNext(it)
                    observer.onCompleted()
                }
                .onFailure(observer::onError)
        }
    }

    private companion object {
        val LESS_THAN_GATEWAY_LIMIT: Duration = Duration.ofSeconds(9)
        val ADMIN: UserPrincipal = UserPrincipal.of(99L, "ADMIN")
        val SELLER: UserPrincipal = UserPrincipal.of(10L, "SELLER")
    }
}
