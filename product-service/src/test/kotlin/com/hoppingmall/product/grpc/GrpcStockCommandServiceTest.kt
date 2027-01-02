package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.cancelConfirmedRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.cancelRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.confirmRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.increaseRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.reserveRequest
import com.hoppingmall.product.internal.domain.repository.AppliedRequestKeyRepository
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.inventory.service.InventoryCancelGate
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.ReserveDeadline
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@DisplayName("gRPC로 받는 재고 확정·취소·증가")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcStockCommandServiceTest {

    private val inventoryCommandService: InventoryCommandService = mock()
    private val appliedRequestKeyRepository: AppliedRequestKeyRepository = mock()
    private val meterRegistry = SimpleMeterRegistry()
    private val service = GrpcInventoryCommandService(
        inventoryCommandService,
        reservationQueue(),
        mock(),
        AppliedRequestKeyGuard(appliedRequestKeyRepository, mock()),
        InventoryCommandRejections(meterRegistry)
    )
    private val callers = Executors.newCachedThreadPool()
    private var reserveThreads = 1
    private var cancelThreads = 1
    private val server by lazy {
        InventoryCommandTestServer(service, reserveThreads = reserveThreads, cancelThreads = cancelThreads, commandThreads = 1)
    }

    @AfterEach
    fun tearDown() {
        callers.shutdownNow()
        server.close()
    }

    @Test
    fun 확정하면_확정함으로_답하고_거절로_세지_않는다() {
        whenever(inventoryCommandService.confirmReservations(listOf("rsv-1", "rsv-2"))).thenReturn(true)

        val answer = server.stub().batchConfirmReservations(confirmRequest("rsv-1", "rsv-2"))

        assertThat(answer.outcomeCase).isEqualTo(BatchConfirmReservationsResponse.OutcomeCase.CONFIRMED)
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED)
    }

    @Test
    fun 확정할_수_없는_예약은_비어_있지_않은_답으로_알리고_한_번_센다() {
        whenever(inventoryCommandService.confirmReservations(any())).thenThrow(ReservationConfirmFailedException())

        val answer = server.stub().batchConfirmReservations(confirmRequest("rsv-1"))

        assertThat(answer.outcomeCase).isEqualTo(BatchConfirmReservationsResponse.OutcomeCase.NOT_CONFIRMABLE)
        assertThat(answer.serializedSize).isPositive()
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED + ("confirm/not_confirmable" to 1.0))
    }

    @Test
    fun 두_취소는_혼잡하면_혼잡으로_답하고_명령마다_따로_센다() {
        doThrow(InventoryBusyException()).whenever(inventoryCommandService).cancelReservations(any())
        doThrow(InventoryBusyException()).whenever(inventoryCommandService).cancelConfirmedReservations(any())

        assertThat(server.stub().batchCancelReservations(cancelRequest("rsv-1")).outcomeCase)
            .isEqualTo(BatchCancelReservationsResponse.OutcomeCase.BUSY)
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED + ("cancel/busy" to 1.0))

        assertThat(server.stub().batchCancelConfirmedReservations(cancelConfirmedRequest("rsv-1")).outcomeCase)
            .isEqualTo(BatchCancelConfirmedReservationsResponse.OutcomeCase.BUSY)
        assertThat(rejected()).isEqualTo(NOTHING_REJECTED + ("cancel/busy" to 1.0) + ("cancel_confirmed/busy" to 1.0))
    }

    @Test
    fun 예약_번호가_하나도_없으면_아무_일도_하지_않고_잘못된_요청으로_거절한다() {
        val calls = listOf<() -> Any>(
            { server.stub().batchConfirmReservations(confirmRequest()) },
            { server.stub().batchCancelReservations(cancelRequest()) },
            { server.stub().batchCancelConfirmedReservations(cancelConfirmedRequest()) }
        )

        val refused = calls.map { call -> assertThrows<StatusRuntimeException> { call() } }

        assertThat(refused.map { it.status.code to it.trailers!!.get(GrpcErrorTrailers.ERROR_CODE) })
            .containsOnly(Status.Code.INVALID_ARGUMENT to "C001")
        verifyNoInteractions(inventoryCommandService)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " "])
    fun 요청_키가_비어_있는_재고_증가는_늘리지_않고_거절한다(requestKey: String) {
        val refused = assertThrows<StatusRuntimeException> { server.stub().increaseStock(increaseRequest(1L, 3, requestKey)) }

        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("IRK001")
        verifyNoInteractions(inventoryCommandService, appliedRequestKeyRepository)
    }

    @Test
    fun 기한이_있는_호출이어도_예약의_예산을_두지_않는다() {
        val budgets = CopyOnWriteArrayList<Long?>()
        whenever(inventoryCommandService.confirmReservations(any())).thenAnswer { budgets.add(ReserveDeadline.current()) }
        doAnswer { budgets.add(ReserveDeadline.current()) }.whenever(inventoryCommandService).cancelReservations(any())
        doAnswer { budgets.add(ReserveDeadline.current()) }.whenever(inventoryCommandService).cancelConfirmedReservations(any())

        server.stub(ANSWER_LIMIT).batchConfirmReservations(confirmRequest("rsv-1"))
        server.stub(ANSWER_LIMIT).batchCancelReservations(cancelRequest("rsv-1"))
        server.stub(ANSWER_LIMIT).batchCancelConfirmedReservations(cancelConfirmedRequest("rsv-1"))

        assertThat(budgets).containsExactly(null, null, null)
    }

    @Test
    fun 예약_스레드가_모두_막혀도_취소와_확정은_답하고_취소_스레드가_모두_막혀도_예약과_확정은_답한다() {
        val stuckReserve = CountDownLatch(1)
        val stuckCancel = CountDownLatch(1)
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer {
            stuckReserve.await(20, TimeUnit.SECONDS)
            mapOf(1L to "rsv-1")
        }
        whenever(inventoryCommandService.confirmReservations(any())).thenReturn(true)
        val reserving = callers.submit(Callable { server.stub().batchReserveStock(reserveRequest("key-1", 1L to 1)) })
        awaitBusy(InventoryCommandTestServer.RESERVE_POOL)

        assertThat(server.stub(ANSWER_LIMIT).batchCancelReservations(cancelRequest("rsv-1")).hasDone()).isTrue()
        assertThat(server.stub(ANSWER_LIMIT).batchConfirmReservations(confirmRequest("rsv-1")).hasConfirmed()).isTrue()
        assertThat(reserving.isDone).isFalse()
        stuckReserve.countDown()
        assertThat(reserving.get(10, TimeUnit.SECONDS).hasReserved()).isTrue()

        doAnswer { stuckCancel.await(20, TimeUnit.SECONDS) }.whenever(inventoryCommandService).cancelConfirmedReservations(any())
        val cancelling = callers.submit(
            Callable { server.stub().batchCancelConfirmedReservations(cancelConfirmedRequest("rsv-1")) }
        )
        awaitBusy(InventoryCommandTestServer.CANCEL_POOL)

        assertThat(server.stub(ANSWER_LIMIT).batchReserveStock(reserveRequest("key-2", 1L to 1)).hasReserved()).isTrue()
        assertThat(server.stub(ANSWER_LIMIT).batchConfirmReservations(confirmRequest("rsv-1")).hasConfirmed()).isTrue()
        assertThat(cancelling.isDone).isFalse()
        stuckCancel.countDown()
        assertThat(cancelling.get(10, TimeUnit.SECONDS).hasDone()).isTrue()
    }

    @Test
    fun 취소가_몰리면_풀에서_줄을_세우지_않고_취소_문이_바로_혼잡으로_거절한다() {
        cancelThreads = InventoryCommandHandlerPoolConfig.CANCEL_THREADS
        val gate = InventoryCancelGate(meterRegistry, permits = 4, waitMs = 60_000, maxWaiting = 100)
        val release = CountDownLatch(1)
        val arrived = AtomicInteger()
        doAnswer {
            arrived.incrementAndGet()
            gate.withPermit { release.await(30, TimeUnit.SECONDS) }
        }.whenever(inventoryCommandService).cancelReservations(any())
        val cancelling = List(104) { callers.submit(Callable { server.stub().batchCancelReservations(cancelRequest("rsv-$it")) }) }
        await().atMost(Duration.ofSeconds(20)).until {
            arrived.get() == 104 && meterRegistry.counter("inventory.cancel.wait").count() == 100.0
        }

        val refused = List(8) { server.stub(ANSWER_LIMIT).batchCancelReservations(cancelRequest("late-$it")) }

        assertThat(refused).allMatch { it.hasBusy() }
        assertThat(cancelling).noneMatch { it.isDone }
        release.countDown()
        assertThat(cancelling.map { it.get(20, TimeUnit.SECONDS) }).allMatch { it.hasDone() }
    }

    private fun awaitBusy(pool: String) =
        await().atMost(Duration.ofSeconds(10)).until { server.pools.executors.getValue(pool).activeCount == 1 }

    private fun rejected(): Map<String, Double> =
        meterRegistry.find("inventory.command.rejected").counters()
            .filter { it.id.getTag("command") != "reserve" }
            .associate { "${it.id.getTag("command")}/${it.id.getTag("reason")}" to it.count() }

    private companion object {
        val ANSWER_LIMIT: Duration = Duration.ofSeconds(5)
        val NOTHING_REJECTED = mapOf("confirm/not_confirmable" to 0.0, "cancel/busy" to 0.0, "cancel_confirmed/busy" to 0.0)
    }
}
