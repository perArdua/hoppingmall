package com.hoppingmall.product.grpc

import com.hoppingmall.product.grpc.BatchReserveStockResponse.OutcomeCase
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.confirmRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.reserveRequest
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.InventoryRequestKeyReservation
import com.hoppingmall.product.inventory.service.InventoryReservationGate
import com.hoppingmall.product.inventory.service.ReserveDeadline
import io.grpc.StatusRuntimeException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("gRPC로 받은 예약이 도착한 순서대로 기다리는 줄")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcReserveArrivalOrderTest {

    private val inventoryCommandService: InventoryCommandService = mock()
    private val requestKeyReservation: InventoryRequestKeyReservation = mock()
    private val callers = Executors.newCachedThreadPool()
    private val release = CountDownLatch(1)
    private val started = CopyOnWriteArrayList<String>()
    private val budgets = CopyOnWriteArrayList<Long?>()
    private var permits = 1
    private var maxWaiting = 100
    private var waitMs = 20_000L
    private var reserveThreads = 1
    private val gate by lazy { InventoryReservationGate(SimpleMeterRegistry(), permits, 0, maxWaiting) }
    private val server by lazy {
        InventoryCommandTestServer(
            GrpcInventoryCommandService(
                inventoryCommandService,
                reservationQueue(gate, requestKeyReservation, waitMs),
                mock(),
                mock(),
                InventoryCommandRejections(SimpleMeterRegistry())
            ),
            reserveThreads = reserveThreads
        )
    }

    @BeforeEach
    fun setUp() {
        whenever(requestKeyReservation.answerWithoutPermit(any(), any())).thenReturn(null)
        whenever(requestKeyReservation.answerAfterBusy(any(), any(), any())).thenAnswer { throw it.getArgument<InventoryBusyException>(2) }
        whenever(requestKeyReservation.replayOrThrow(any(), any(), any()))
            .thenAnswer { throw it.getArgument<InventoryInsufficientStockException>(2) }
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer {
            val key = it.getArgument<String>(1)
            started += key
            budgets += ReserveDeadline.current()
            if (key.startsWith("holding")) release.await(20, TimeUnit.SECONDS)
            mapOf(HOT to "rsv-$key")
        }
    }

    @AfterEach
    fun tearDown() {
        release.countDown()
        callers.shutdownNow()
        server.close()
    }

    @Test
    fun 허가가_모두_쓰이면_거절하지_않고_온_순서대로_예약한다() {
        reserveThreads = 4
        val holding = hold(1)
        val waiting = lineUp(10)

        release.countDown()

        assertThat((holding + waiting).map { it.get(20, TimeUnit.SECONDS).outcomeCase }).containsOnly(OutcomeCase.RESERVED)
        assertThat(started.drop(1)).isEqualTo(List(10) { "waiting-$it" })
    }

    @Test
    fun 한_상품에_80건이_기다려도_예약_스레드를_쓰지_않아_다른_상품의_예약과_확정이_바로_끝난다() {
        permits = 8
        reserveThreads = 9
        hold(8)
        val waiting = lineUp(80)
        await().atMost(Duration.ofSeconds(10)).until { server.pools.executors.getValue(InventoryCommandTestServer.RESERVE_POOL).activeCount == 8 }

        val other = server.stub(Duration.ofSeconds(3)).batchReserveStock(reserveRequest("other", OTHER to 1))
        server.stub(Duration.ofSeconds(3)).batchConfirmReservations(confirmRequest("rsv-1"))

        assertThat(other.outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(waiting).noneMatch { it.isDone }
        assertThat(gate.waiting()).isEqualTo(80)
    }

    @Test
    fun 줄이_가득_차면_기다리지_않고_바로_바쁨으로_답한다() {
        maxWaiting = 2
        reserveThreads = 2
        hold(1)
        lineUp(2)

        assertThat(reserve("refused").outcomeCase).isEqualTo(OutcomeCase.BUSY)
        assertThat(gate.waiting()).isEqualTo(2)
    }

    @Test
    fun 차례를_기다린_시간이_상한을_넘으면_예약하지_않고_바쁨으로_답한다() {
        waitMs = 100
        reserveThreads = 2
        hold(1)

        assertThat(reserve("late").outcomeCase).isEqualTo(OutcomeCase.BUSY)

        verify(inventoryCommandService, never()).batchReserveStock(any(), eq("late"))
        assertThat(gate.waiting()).isZero()
    }

    @Test
    fun 줄이_가득_차거나_기다리다_시간이_지나도_같은_키의_예약이_생겼으면_바쁨_대신_돌려준다() {
        maxWaiting = 1
        waitMs = 2_000
        reserveThreads = 3
        hold(1)
        whenever(requestKeyReservation.answerAfterBusy(any(), any(), any())).thenAnswer {
            budgets += ReserveDeadline.current()
            mapOf(HOT to "rsv-before")
        }
        val timedOut = callers.submit(Callable { reserve("late", Duration.ofSeconds(10)) })
        await().atMost(Duration.ofSeconds(10)).until { gate.waiting() == 1 }

        val refused = reserve("queue-full", Duration.ofSeconds(10))

        assertThat(gate.waiting()).isEqualTo(1)
        assertThat(refused.reserved.reservationsList.single().reservationId).isEqualTo("rsv-before")
        assertThat(timedOut.get(10, TimeUnit.SECONDS).reserved.reservationsList.single().reservationId).isEqualTo("rsv-before")
        assertThat(started).containsExactly("holding-0")
        assertThat(budgets.drop(1)).hasSize(2).doesNotContainNull()
    }

    @Test
    fun 호출의_예산이_먼저_끝나면_예산까지만_기다린다() {
        reserveThreads = 2
        hold(1)
        val startedAt = System.nanoTime()

        val answer = server.stub(Duration.ofMillis(2_500)).batchReserveStock(reserveRequest("late", HOT to 1))

        assertThat(answer.outcomeCase).isEqualTo(OutcomeCase.BUSY)
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofMillis(2_400))
    }

    @Test
    fun 기다린_시간은_예약의_예산에서_빠진다() {
        reserveThreads = 2
        hold(1)
        val sentAt = System.currentTimeMillis()
        val waiting = callers.submit(
            Callable { server.stub(Duration.ofSeconds(6)).batchReserveStock(reserveRequest("waiting", HOT to 1)) }
        )
        await().atMost(Duration.ofSeconds(10)).until { gate.waiting() == 1 }
        Thread.sleep(500)

        release.countDown()
        waiting.get(10, TimeUnit.SECONDS)

        assertThat(budgets.last()!!).isBetween(sentAt + 4_900, sentAt + 5_400)
    }

    @Test
    fun 부른_쪽이_떠난_예약은_줄에서_빠지고_차례가_와도_예약하지_않는다() {
        reserveThreads = 2
        hold(1)

        val leaving = InventoryCommandServiceGrpc.newFutureStub(server.channel).batchReserveStock(reserveRequest("gone", HOT to 1))
        await().atMost(Duration.ofSeconds(10)).until { gate.waiting() == 1 }
        leaving.cancel(true)
        await().atMost(Duration.ofSeconds(10)).until { gate.waiting() == 0 }
        release.countDown()

        assertThat(reserve("next").outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(started).doesNotContain("gone")
    }

    @Test
    fun 줄을_서자마자_재고가_모자라거나_같은_키의_예약이_있으면_기다리지_않고_답한다() {
        reserveThreads = 2
        hold(1)
        whenever(requestKeyReservation.answerWithoutPermit(eq("sold-out"), any())).thenAnswer { throw InventoryInsufficientStockException() }
        whenever(requestKeyReservation.answerWithoutPermit(eq("again"), any())).thenReturn(mapOf(HOT to "rsv-before"))

        assertThat(reserve("sold-out").outcomeCase).isEqualTo(OutcomeCase.SOLD_OUT)
        assertThat(reserve("again").reserved.reservationsList.single().reservationId).isEqualTo("rsv-before")
        assertThat(gate.waiting()).isZero()
    }

    @Test
    fun 기다리는_동안_재고가_떨어지면_차례를_기다리지_않고_재고_부족으로_답하되_같은_키의_예약이_있으면_돌려준다() {
        reserveThreads = 3
        hold(1)
        whenever(requestKeyReservation.replayOrThrow(eq("waiting-1"), any(), any())).thenReturn(mapOf(HOT to "rsv-before"))
        val waiting = lineUp(2)

        gate.answerSoldOut(gate.waitingFor(listOf(HOT)))

        assertThat(waiting[0].get(10, TimeUnit.SECONDS).outcomeCase).isEqualTo(OutcomeCase.SOLD_OUT)
        assertThat(waiting[1].get(10, TimeUnit.SECONDS).reserved.reservationsList.single().reservationId).isEqualTo("rsv-before")
        verify(inventoryCommandService, never()).batchReserveStock(any(), argThat { startsWith("waiting") })
    }

    @Test
    fun 차례가_온_예약은_얻은_허가를_그대로_써서_허가를_다시_얻으려다_거절되지_않는다() {
        whenever(inventoryCommandService.batchReserveStock(any(), eq("nested"))).thenAnswer {
            gate.withPermits(listOf(HOT)) { mapOf(HOT to "rsv-nested") }
        }

        assertThat(reserve("nested").outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(gate.minAvailable()).isEqualTo(1)
    }

    @Test
    fun 예약이_실패로_끝나도_다음_차례가_온다() {
        reserveThreads = 2
        whenever(inventoryCommandService.batchReserveStock(any(), eq("broken"))).thenAnswer { error("고장") }

        repeat(3) { assertThrows<StatusRuntimeException> { reserve("broken") } }

        assertThat(reserve("next").outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(gate.minAvailable()).isEqualTo(1)
    }

    private fun hold(count: Int): List<Future<BatchReserveStockResponse>> {
        val holding = List(count) { callers.submit(Callable { reserve("holding-$it") }) }
        await().atMost(Duration.ofSeconds(10)).until { started.size == count }
        return holding
    }

    private fun lineUp(count: Int): List<Future<BatchReserveStockResponse>> = List(count) { index ->
        callers.submit(Callable { reserve("waiting-$index") })
            .also { await().pollInterval(Duration.ofMillis(2)).atMost(Duration.ofSeconds(10)).until { gate.waiting() == index + 1 } }
    }

    private fun reserve(key: String, deadline: Duration? = null): BatchReserveStockResponse =
        server.stub(deadline).batchReserveStock(reserveRequest(key, HOT to 1))

    private companion object {
        const val HOT = 1L
        const val OTHER = 2L
    }
}
