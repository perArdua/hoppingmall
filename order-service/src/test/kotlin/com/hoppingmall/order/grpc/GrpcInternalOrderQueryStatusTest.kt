package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.GrpcServerExceptionMappingInterceptor
import com.hoppingmall.common.grpc.InternalTokenServerInterceptor
import com.hoppingmall.order.internal.InternalOrderQueryService
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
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
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import org.springframework.dao.DataAccessResourceFailureException
import java.util.Optional
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("주문·정산용 내부 조회 gRPC의 응답 상태")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcInternalOrderQueryStatusTest {

    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val refundItemRepository: RefundItemRepository = mock()
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        val service = GrpcOrderQueryService(
            orderRepository,
            orderItemRepository,
            mock(),
            InternalOrderQueryService(orderRepository, orderItemRepository, refundItemRepository)
        )
        server = InProcessServerBuilder.forName(name)
            .addService(service)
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
    fun 판매자_id가_없거나_0_이하면_INVALID_ARGUMENT이고_조회하지_않는다() {
        val requests = listOf(
            period().clearSellerUserId().build(),
            period().setSellerUserId(-1L).build()
        )

        assertPeriodRequestsRejected(requests)
    }

    @Test
    fun 기간이_비었거나_오프셋_없는_ISO_시각이_아니면_INVALID_ARGUMENT이고_조회하지_않는다() {
        val invalidTimes = listOf("", " ", "2026-11-14", "2026-11-14 00:00:00", "2026-13-01T00:00:00", "2026-11-14T00:00:00+09:00")
        val requests = invalidTimes.flatMap {
            listOf(period().setPeriodStart(it).build(), period().setPeriodEnd(it).build())
        }

        assertPeriodRequestsRejected(requests)
    }

    @Test
    fun 예약_id가_500개를_넘으면_중복이어도_INVALID_ARGUMENT이고_조회하지_않는다() {
        val distinct = TerminalCheckRequest.newBuilder().addAllReservationIds((1..501).map { "rsv-$it" }).build()
        val duplicated = TerminalCheckRequest.newBuilder().addAllReservationIds(List(501) { "rsv-1" }).build()

        listOf(distinct, duplicated).forEach { request ->
            assertThat(statusOf { stub().checkOrdersTerminal(request) }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        }
        verifyNoInteractions(orderRepository, orderItemRepository)
    }

    @Test
    fun 예약_id가_500개면_받고_빈_목록도_받는다() {
        val full = TerminalCheckRequest.newBuilder().addAllReservationIds((1..500).map { "rsv-$it" }).build()

        assertThat(stub().checkOrdersTerminal(full).terminalReservationIdsList).isEmpty()
        assertThat(stub().checkOrdersTerminal(TerminalCheckRequest.getDefaultInstance()))
            .isEqualTo(TerminalCheckResponse.getDefaultInstance())
    }

    @Test
    fun DB_오류는_네_조회_모두_INTERNAL이다() {
        val failure = DataAccessResourceFailureException("연결 실패")
        whenever(orderRepository.findById(any())).thenThrow(failure)
        whenever(orderItemRepository.findByReservationIdIn(any())).thenThrow(failure)
        whenever(orderItemRepository.findDeliveredItemsBySellerAndPeriod(any(), any(), any())).thenThrow(failure)
        whenever(refundItemRepository.findSettlementRefundsBySellerAndPeriod(any(), any(), any())).thenThrow(failure)

        assertThat(callAll(stub())).containsOnly(Status.Code.INTERNAL)
    }

    @Test
    fun 내부_토큰이_없으면_네_조회_모두_UNAUTHENTICATED이고_조회하지_않는다() {
        assertThat(callAll(OrderQueryServiceGrpc.newBlockingStub(channel))).containsOnly(Status.Code.UNAUTHENTICATED)
        verifyNoInteractions(orderRepository, orderItemRepository, refundItemRepository)
    }

    @Test
    fun 네_조회의_DB_작업은_기본_디스패처_스레드_수보다_많이_동시에_돈다() {
        val concurrent = maxOf(2, Runtime.getRuntime().availableProcessors()) + 1
        val order = OrderIdRequest.newBuilder().setOrderId(1L).build()
        val reservation = TerminalCheckRequest.newBuilder().addReservationIds("rsv-1").build()
        val stub = OrderQueryServiceGrpc.newFutureStub(channel).withInterceptors(tokenHeader())

        assertRunsConcurrently(concurrent, { whenever(orderRepository.findById(any())).thenAnswer(it) }, Optional.empty<Order>()) {
            stub.getOrderSummary(order)
        }
        assertRunsConcurrently(concurrent, { whenever(orderItemRepository.findByReservationIdIn(any())).thenAnswer(it) }) {
            stub.checkOrdersTerminal(reservation)
        }
        assertRunsConcurrently(
            concurrent, { whenever(orderItemRepository.findDeliveredItemsBySellerAndPeriod(any(), any(), any())).thenAnswer(it) }
        ) { stub.findDeliveredItemsBySellerAndPeriod(period().build()) }
        assertRunsConcurrently(
            concurrent, { whenever(refundItemRepository.findSettlementRefundsBySellerAndPeriod(any(), any(), any())).thenAnswer(it) }
        ) { stub.findCompletedRefundsBySellerAndPeriod(period().build()) }
    }

    private fun assertRunsConcurrently(
        concurrent: Int,
        stubQuery: (Answer<Any>) -> Unit,
        result: Any = emptyList<Any>(),
        call: () -> Future<*>
    ) {
        val entered = CountDownLatch(concurrent)
        val waited = ConcurrentLinkedQueue<Boolean>()
        stubQuery(Answer {
            entered.countDown()
            waited.add(entered.await(5, TimeUnit.SECONDS))
            result
        })

        val calls = List(concurrent) { call() }

        calls.forEach { runCatching { it.get(30, TimeUnit.SECONDS) } }
        assertThat(waited.toList()).isEqualTo(List(concurrent) { true })
    }

    private fun assertPeriodRequestsRejected(requests: List<SellerPeriodRequest>) {
        requests.forEach { request ->
            assertThat(statusOf { stub().findDeliveredItemsBySellerAndPeriod(request) })
                .describedAs("배송 완료 항목 $request").isEqualTo(Status.Code.INVALID_ARGUMENT)
            assertThat(statusOf { stub().findCompletedRefundsBySellerAndPeriod(request) })
                .describedAs("완료 환불 $request").isEqualTo(Status.Code.INVALID_ARGUMENT)
        }
        verifyNoInteractions(orderItemRepository, refundItemRepository)
    }

    private fun callAll(stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub): List<Status.Code> = listOf(
        statusOf { stub.getOrderSummary(OrderIdRequest.newBuilder().setOrderId(1L).build()) },
        statusOf { stub.checkOrdersTerminal(TerminalCheckRequest.newBuilder().addReservationIds("rsv-1").build()) },
        statusOf { stub.findDeliveredItemsBySellerAndPeriod(period().build()) },
        statusOf { stub.findCompletedRefundsBySellerAndPeriod(period().build()) }
    )

    private fun statusOf(call: () -> Any): Status.Code =
        assertThrows<StatusRuntimeException> { call() }.status.code

    private fun stub(): OrderQueryServiceGrpc.OrderQueryServiceBlockingStub =
        OrderQueryServiceGrpc.newBlockingStub(channel).withInterceptors(tokenHeader())

    private fun tokenHeader() = MetadataUtils.newAttachHeadersInterceptor(
        Metadata().apply { put(InternalTokenServerInterceptor.INTERNAL_TOKEN_KEY, TOKEN) }
    )

    private fun period() = SellerPeriodRequest.newBuilder()
        .setSellerUserId(7L)
        .setPeriodStart("2026-11-14T00:00:00")
        .setPeriodEnd("2026-11-15T00:00:00")

    companion object {
        private const val TOKEN = "test-internal-token"
    }
}
