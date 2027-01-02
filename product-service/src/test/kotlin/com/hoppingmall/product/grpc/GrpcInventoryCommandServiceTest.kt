package com.hoppingmall.product.grpc

import com.hoppingmall.common.config.TraceCommentStatementInspector
import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.common.grpc.GrpcRequestContextKeys
import com.hoppingmall.product.grpc.BatchReserveStockResponse.OutcomeCase
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.reserveRequest
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import com.hoppingmall.product.inventory.service.HeldStockReader
import com.hoppingmall.product.inventory.service.HeldStockReader.ShortStock
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.ReserveDeadline
import io.grpc.Context
import io.grpc.Deadline
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.MetadataUtils
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DisplayName("gRPC로 받는 재고 예약")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcInventoryCommandServiceTest {

    private val inventoryCommandService: InventoryCommandService = mock()
    private val heldStockReader: HeldStockReader = mock()
    private val meterRegistry = SimpleMeterRegistry()
    private val service = GrpcInventoryCommandService(
        inventoryCommandService, reservationQueue(), heldStockReader, mock(), InventoryCommandRejections(meterRegistry)
    )
    private val server = InventoryCommandTestServer(service, reserveThreads = 1)
    private val callers = Executors.newCachedThreadPool()

    @AfterEach
    fun tearDown() {
        callers.shutdownNow()
        server.close()
    }

    enum class Rejection(val outcome: OutcomeCase, val reason: String, val exception: () -> RuntimeException) {
        SOLD_OUT(OutcomeCase.SOLD_OUT, "sold_out", { InventoryInsufficientStockException() }),
        BUSY(OutcomeCase.BUSY, "busy", { InventoryBusyException() }),
        BUDGET_EXCEEDED(OutcomeCase.BUDGET_EXCEEDED, "budget_exceeded", { InventoryBudgetExceededException() }),
        KEY_CONFLICT(OutcomeCase.KEY_CONFLICT, "key_conflict", { ReservationRequestKeyConflictException() })
    }

    @Test
    fun 상품마다의_예약_번호를_모두_답하고_거절로_세지_않는다() {
        whenever(inventoryCommandService.batchReserveStock(listOf(1L to 2, 2L to 3), "key-1"))
            .thenReturn(mapOf(1L to "rsv-1", 2L to "rsv-2"))

        val answer = server.stub().batchReserveStock(reserveRequest("key-1", 1L to 2, 2L to 3))

        assertThat(answer.outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(answer.reserved.reservationsList.map { it.productId to it.reservationId })
            .containsExactly(1L to "rsv-1", 2L to "rsv-2")
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @Test
    fun 거절_종류마다의_지표가_처음부터_0으로_있다() {
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @ParameterizedTest
    @EnumSource(Rejection::class)
    fun 거절은_상태_OK의_값으로_답하고_그_종류만_한_번_센다(rejection: Rejection) {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw rejection.exception() }

        val answer = server.stub().batchReserveStock(REQUEST)

        assertThat(answer.outcomeCase).isEqualTo(rejection.outcome)
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED + (rejection.reason to 1.0))
    }

    @Test
    fun 재고가_모자라면_상품마다_결제를_기다리는_수량과_풀리는_시각을_함께_답하고_시각을_모르면_비운다() {
        val heldUntil = LocalDateTime.of(2027, 1, 1, 9, 30)
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw InventoryInsufficientStockException() }
        whenever(heldStockReader.shortOf(listOf(1L to 2, 2L to 3)))
            .thenReturn(listOf(ShortStock(1L, 4, true, heldUntil), ShortStock(2L, 0, false, null)))

        val shortStocks = server.stub().batchReserveStock(reserveRequest("key-1", 1L to 2, 2L to 3)).soldOut.shortStocksList

        assertThat(shortStocks.map { it.productId }).containsExactly(1L, 2L)
        assertThat(shortStocks.map { it.heldQuantity }).containsExactly(4L, 0L)
        assertThat(shortStocks.map { it.mayReturn }).containsExactly(true, false)
        assertThat(shortStocks[0].heldUntilEpochMillis)
            .isEqualTo(heldUntil.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        assertThat(shortStocks[1].hasHeldUntilEpochMillis()).isFalse()
    }

    @Test
    fun 담긴_상품이_없으면_예약하지_않고_잘못된_요청으로_거절한다() {
        val refused = assertThrows<StatusRuntimeException> { server.stub().batchReserveStock(reserveRequest("key-1")) }

        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("C001")
        verifyNoInteractions(inventoryCommandService)
    }

    @Test
    fun 비어_있는_요청_키도_키가_있는_예약으로_넘겨_키_없는_예약이_되지_않는다() {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenReturn(mapOf(1L to "rsv-1"))

        server.stub().batchReserveStock(reserveRequest("", 1L to 2))

        verify(inventoryCommandService).batchReserveStock(any(), eq(""))
        verify(inventoryCommandService, never()).batchReserveStock(any())
    }

    @Test
    fun 같은_스레드에서_이어진_호출은_앞_호출의_예산을_보지_않는다() {
        val seen = CopyOnWriteArrayList<Pair<Thread, Long?>>()
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer {
            seen.add(Thread.currentThread() to ReserveDeadline.current())
            if (seen.size == 2) throw IllegalStateException("고장")
            mapOf(1L to "rsv-1")
        }

        server.stub(FIVE_SECONDS_OF_BUDGET).batchReserveStock(REQUEST)
        assertThrows<StatusRuntimeException> { server.stub(FIVE_SECONDS_OF_BUDGET).batchReserveStock(REQUEST) }
        server.stub().batchReserveStock(REQUEST)

        assertThat(seen.map { it.first }.distinct()).hasSize(1)
        assertThat(seen.map { it.second != null }).containsExactly(true, true, false)
    }

    @Test
    fun 스레드를_기다린_시간도_예산에서_빠진다() {
        val occupied = occupyOnlyThread()
        val budgetEnd = CopyOnWriteArrayList<Long?>()
        whenever(inventoryCommandService.batchReserveStock(any(), eq("waiting"))).thenAnswer {
            budgetEnd.add(ReserveDeadline.current())
            mapOf(1L to "rsv-1")
        }

        val sentAt = System.currentTimeMillis()
        val waiting = callers.submit { server.stub(FIVE_SECONDS_OF_BUDGET).batchReserveStock(reserveRequest("waiting", 1L to 1)) }
        awaitQueued()
        Thread.sleep(QUEUE_WAIT_MS)
        occupied.countDown()
        waiting.get(10, TimeUnit.SECONDS)

        val startedAt = System.currentTimeMillis()
        assertThat(startedAt - sentAt).isGreaterThanOrEqualTo(QUEUE_WAIT_MS)
        assertThat(budgetEnd.single()!!).isLessThan(sentAt + 5_000 + QUEUE_WAIT_MS / 2)
    }

    @Test
    fun 스레드를_얻기_전에_기한이_지난_예약은_시작하지_않는다() {
        val occupied = occupyOnlyThread()

        val gaveUp = assertThrows<StatusRuntimeException> {
            server.stub(Duration.ofMillis(300)).batchReserveStock(reserveRequest("expired", 1L to 1))
        }
        occupied.countDown()
        await().atMost(Duration.ofSeconds(10)).until { server.pools.openCalls().isEmpty() }

        assertThat(gaveUp.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        verify(inventoryCommandService, never()).batchReserveStock(any(), eq("expired"))
    }

    @Test
    fun 기한이_이미_지난_채_시작한_예약은_기한_없이_돌지_않고_예산_초과로_답한다() {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer {
            ReserveDeadline.check()
            mapOf(1L to "rsv-1")
        }
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val expired = Context.current().withDeadline(Deadline.after(-1, TimeUnit.MILLISECONDS), scheduler)

        val answer = try {
            expired.call { runBlocking { service.batchReserveStock(REQUEST) } }
        } finally {
            expired.cancel(null)
            scheduler.shutdownNow()
        }

        assertThat(answer.outcomeCase).isEqualTo(OutcomeCase.BUDGET_EXCEEDED)
    }

    @Test
    fun 예약이_도는_스레드에서_쓰는_SQL에_부른_쪽의_추적_값과_사용자가_붙는다() {
        val comments = CopyOnWriteArrayList<String>()
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer {
            comments.add(TraceCommentStatementInspector().inspect("INSERT"))
            mapOf(1L to "rsv-1")
        }
        val headers = Metadata().apply {
            put(GrpcRequestContextKeys.TRACE_ID, TRACE_ID)
            put(GrpcRequestContextKeys.USER_ID, "42")
        }

        server.stub().withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers)).batchReserveStock(REQUEST)

        assertThat(comments).containsExactly("/* traceId=$TRACE_ID userId=42 */ INSERT")
    }

    private fun occupyOnlyThread(): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        whenever(inventoryCommandService.batchReserveStock(any(), eq("occupying"))).thenAnswer {
            entered.countDown()
            release.await(20, TimeUnit.SECONDS)
            mapOf(1L to "rsv-0")
        }
        callers.submit { server.stub().batchReserveStock(reserveRequest("occupying", 1L to 1)) }
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue()
        return release
    }

    private fun awaitQueued() {
        val queue = server.pools.executors.getValue(InventoryCommandTestServer.RESERVE_POOL).queue
        await().atMost(Duration.ofSeconds(10)).until { queue.size == 1 }
    }

    private fun rejected(): Map<String, Double> =
        meterRegistry.find("inventory.command.rejected").tag("command", "reserve").counters()
            .associate { it.id.getTag("reason")!! to it.count() }

    private companion object {
        const val QUEUE_WAIT_MS = 1_000L
        const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        val FIVE_SECONDS_OF_BUDGET: Duration = Duration.ofSeconds(6)
        val REQUEST = reserveRequest("key-1", 1L to 1)
        val NOTHING_REJECTED = mapOf("sold_out" to 0.0, "busy" to 0.0, "budget_exceeded" to 0.0, "key_conflict" to 0.0)
    }
}
