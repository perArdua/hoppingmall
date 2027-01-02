package com.hoppingmall.user.grpc

import com.hoppingmall.common.grpc.GrpcServerExceptionMappingInterceptor
import com.hoppingmall.common.grpc.InternalTokenServerInterceptor
import com.hoppingmall.user.domain.Seller
import com.hoppingmall.user.domain.repository.SellerRepository
import com.hoppingmall.user.internal.InternalUserController
import com.hoppingmall.user.support.fixture.fixture
import com.hoppingmall.user.support.withId
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.MetadataUtils
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.HttpStatus
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@DisplayName("판매자 내부 조회 gRPC")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcSellerQueryServiceTest {

    private val sellerRepository: SellerRepository = mock()
    private val http = InternalUserController(sellerRepository)
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name)
            .addService(GrpcSellerQueryService(sellerRepository))
            .intercept(GrpcServerExceptionMappingInterceptor())
            .intercept(InternalTokenServerInterceptor(TOKEN))
            .build()
            .start()
        channel = InProcessChannelBuilder.forName(name).build()
    }

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
        server.shutdownNow()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun 승인_상태마다_HTTP와_같은_값을_답한다() {
        val sellers = mapOf(
            "PENDING" to seller(),
            "APPROVED" to seller().apply { approve() },
            "REJECTED" to seller().apply { reject("서류가 흐립니다") }
        )

        sellers.forEach { (status, seller) ->
            whenever(sellerRepository.findNullableByUserId(USER_ID)).thenReturn(seller)

            val overHttp = http.getSellerByUserId(USER_ID).body!!
            val overGrpc = stub().findSellerByUserId(request(USER_ID))

            assertThat(overGrpc.asHttpDto()).isEqualTo(overHttp)
            assertThat(overGrpc.asHttpDto())
                .isEqualTo(InternalUserController.SellerResponse(SELLER_ID, USER_ID, "123-45-67890", status))
        }
    }

    @Test
    fun 판매자가_없으면_HTTP는_404이고_gRPC는_NOT_FOUND다() {
        whenever(sellerRepository.findNullableByUserId(USER_ID)).thenReturn(null)

        assertThat(http.getSellerByUserId(USER_ID).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(statusOf { stub().findSellerByUserId(request(USER_ID)) }).isEqualTo(Status.Code.NOT_FOUND)
    }

    @Test
    fun 사용자_id가_없거나_0_이하면_INVALID_ARGUMENT이고_조회하지_않는다() {
        listOf(SellerByUserIdRequest.getDefaultInstance(), request(-1L)).forEach { request ->
            assertThat(statusOf { stub().findSellerByUserId(request) }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        }
        verifyNoInteractions(sellerRepository)
    }

    @Test
    fun 가장_작은_사용자_id_1은_거절하지_않고_조회한다() {
        whenever(sellerRepository.findNullableByUserId(1L)).thenReturn(null, Seller.fixture(userId = 1L).withId(SELLER_ID))

        assertThat(statusOf { stub().findSellerByUserId(request(1L)) }).isEqualTo(Status.Code.NOT_FOUND)
        assertThat(stub().findSellerByUserId(request(1L)).userId).isEqualTo(1L)
    }

    @Test
    fun DB_오류는_INTERNAL이다() {
        whenever(sellerRepository.findNullableByUserId(any())).thenThrow(DataAccessResourceFailureException("연결 실패"))

        assertThat(statusOf { stub().findSellerByUserId(request(USER_ID)) }).isEqualTo(Status.Code.INTERNAL)
    }

    @Test
    fun 내부_토큰이_없으면_UNAUTHENTICATED이고_조회하지_않는다() {
        val withoutToken = SellerQueryServiceGrpc.newBlockingStub(channel)

        assertThat(statusOf { withoutToken.findSellerByUserId(request(USER_ID)) }).isEqualTo(Status.Code.UNAUTHENTICATED)
        verifyNoInteractions(sellerRepository)
    }

    @Test
    fun DB_조회는_기본_디스패처_스레드_수보다_많이_동시에_돈다() {
        val concurrent = maxOf(2, Runtime.getRuntime().availableProcessors()) + 1
        val entered = CountDownLatch(concurrent)
        val waited = ConcurrentLinkedQueue<Boolean>()
        whenever(sellerRepository.findNullableByUserId(any())).thenAnswer {
            entered.countDown()
            waited.add(entered.await(5, TimeUnit.SECONDS))
            null
        }
        val stub = SellerQueryServiceGrpc.newFutureStub(channel).withInterceptors(tokenHeader())

        val calls = List(concurrent) { stub.findSellerByUserId(request(USER_ID)) }

        calls.forEach { runCatching { it.get(30, TimeUnit.SECONDS) } }
        assertThat(waited.toList()).isEqualTo(List(concurrent) { true })
    }

    private fun seller(): Seller = Seller.fixture(userId = USER_ID).withId(SELLER_ID)

    private fun request(userId: Long): SellerByUserIdRequest = SellerByUserIdRequest.newBuilder().setUserId(userId).build()

    private fun statusOf(call: () -> Any): Status.Code =
        assertThrows<StatusRuntimeException> { call() }.status.code

    private fun stub(): SellerQueryServiceGrpc.SellerQueryServiceBlockingStub =
        SellerQueryServiceGrpc.newBlockingStub(channel).withInterceptors(tokenHeader())

    private fun tokenHeader() = MetadataUtils.newAttachHeadersInterceptor(
        Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, TOKEN) }
    )

    companion object {
        private const val TOKEN = "test-internal-token"
        private const val SELLER_ID = 5L
        private const val USER_ID = 7L
    }
}

fun SellerResponse.asHttpDto() = InternalUserController.SellerResponse(
    id = id,
    userId = userId,
    businessNumber = businessNumber,
    approvalStatus = approvalStatus
)
