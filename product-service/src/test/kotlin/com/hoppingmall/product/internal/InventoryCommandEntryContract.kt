package com.hoppingmall.product.internal

import com.hoppingmall.product.internal.enums.AppliedRequestOperation
import com.hoppingmall.product.internal.exception.InvalidRequestKeyException
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.exception.InvalidReservationRequestKeyException
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.InventoryInvalidQuantityException
import com.hoppingmall.product.inventory.exception.InventoryInvalidStockChangeQuantityException
import com.hoppingmall.product.inventory.exception.InventoryNotFoundException
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import com.hoppingmall.product.inventory.service.InventoryCommandService
import com.hoppingmall.product.inventory.service.ReserveDeadline
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.dao.DataIntegrityViolationException
import java.sql.SQLIntegrityConstraintViolationException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class InventoryCommandEntryContract {

    protected val inventoryCommandService: InventoryCommandService = mock()
    protected val appliedRequestKeyGuard: AppliedRequestKeyGuard = mock()

    protected abstract val caller: InventoryCommandCaller

    enum class Refusal(val code: String, val exception: () -> RuntimeException) {
        SOLD_OUT("INV002", { InventoryInsufficientStockException() }),
        BUSY("INV005", { InventoryBusyException() }),
        BUDGET_EXCEEDED("INV006", { InventoryBudgetExceededException() }),
        INVALID_QUANTITY("INV007", { InventoryInvalidQuantityException() }),
        INVALID_STOCK_CHANGE_QUANTITY("INV008", { InventoryInvalidStockChangeQuantityException() }),
        REQUEST_KEY_REUSED("INV009", { ReservationRequestKeyConflictException() }),
        MALFORMED_REQUEST_KEY("INV010", { InvalidReservationRequestKeyException() }),
        INVENTORY_NOT_FOUND("INV001", { InventoryNotFoundException() }),
        MALFORMED_INCREASE_KEY("IRK001", { InvalidRequestKeyException() }),
        INVALID_STATE("C002", { IllegalStateException("상태 오류") }),
        DUPLICATE_RESOURCE("C003", { DataIntegrityViolationException("중복", SQLIntegrityConstraintViolationException("중복", "23000", 1062)) })
    }

    @Test
    fun 예약_예산을_알리면_받은_시각에_예산을_더한_기한으로_예약하고_부를_때마다_새로_잰다() {
        val deadlines = deadlinesSeenByReserve()

        repeat(2) {
            deadlines.clear()
            val before = System.currentTimeMillis()

            val answer = caller.reserve(ITEMS, requestKey = "key-1", budget = Duration.ofSeconds(5))

            val after = System.currentTimeMillis()
            assertThat(answer).isEqualTo(CallerAnswer.Reserved(RESERVED))
            assertThat(deadlines.single()).isBetween(before + 4_900, after + 5_000)
        }
    }

    @Test
    fun 예약_예산을_알리지_않으면_기한_없이_예약하고_앞_요청의_기한이_남지_않는다() {
        val deadlines = deadlinesSeenByReserve()

        caller.reserve(ITEMS, requestKey = "key-1", budget = Duration.ofSeconds(5))
        caller.reserve(ITEMS, requestKey = "key-1")

        assertThat(deadlines).hasSize(2)
        assertThat(deadlines.first()).isNotNull()
        assertThat(deadlines.last()).isNull()
    }

    @Test
    fun 예약이_거절돼도_기한은_다음_요청에_남지_않는다() {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenThrow(InventoryBusyException())
        assertThat(caller.reserve(ITEMS, requestKey = "key-1", budget = Duration.ofSeconds(5))).isEqualTo(CallerAnswer.Refused("INV005"))
        val deadlines = CopyOnWriteArrayList<Long?>()
        doAnswer { deadlines.add(ReserveDeadline.current()) }.whenever(inventoryCommandService).cancelReservations(any())

        caller.cancel(RESERVATIONS)

        assertThat(deadlines).containsExactly(null)
    }

    @Test
    fun 예약_요청_키가_있으면_키와_함께_없으면_키_없이_예약한다() {
        whenever(inventoryCommandService.batchReserveStock(ITEMS, "key-1")).thenReturn(RESERVED)
        whenever(inventoryCommandService.batchReserveStock(ITEMS)).thenReturn(mapOf(1L to "rsv-3"))

        assertThat(caller.reserve(ITEMS, requestKey = "key-1")).isEqualTo(CallerAnswer.Reserved(RESERVED))
        assertThat(caller.reserve(ITEMS)).isEqualTo(CallerAnswer.Reserved(mapOf(1L to "rsv-3")))
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 모든_명령은_거절한_이유의_코드를_그대로_돌려준다(refusal: Refusal) {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw refusal.exception() }
        doAnswer { throw refusal.exception() }.whenever(inventoryCommandService).confirmReservations(any())
        doAnswer { throw refusal.exception() }.whenever(inventoryCommandService).cancelReservations(any())
        doAnswer { throw refusal.exception() }.whenever(inventoryCommandService).cancelConfirmedReservations(any())
        doAnswer { throw refusal.exception() }.whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())

        assertThat(allCommands()).containsOnly(CallerAnswer.Refused(refusal.code))
    }

    @Test
    fun 예상하지_못한_오류는_거절이_아니라_실패다() {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw RuntimeException("고장") }
        doThrow(RuntimeException("고장")).whenever(inventoryCommandService).confirmReservations(any())
        doThrow(RuntimeException("고장")).whenever(inventoryCommandService).cancelReservations(any())
        doThrow(RuntimeException("고장")).whenever(inventoryCommandService).cancelConfirmedReservations(any())
        doThrow(RuntimeException("고장")).whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())

        assertThat(allCommands()).containsOnly(CallerAnswer.Failed)
    }

    @Test
    fun 확정할_수_없는_예약은_거절이_아니라_확정하지_못했다는_답이다() {
        whenever(inventoryCommandService.confirmReservations(RESERVATIONS))
            .thenReturn(true)
            .thenThrow(ReservationConfirmFailedException())

        assertThat(caller.confirm(RESERVATIONS)).isEqualTo(CallerAnswer.Confirmed(true))
        assertThat(caller.confirm(RESERVATIONS)).isEqualTo(CallerAnswer.Confirmed(false))
    }

    @Test
    fun 두_취소는_받은_예약_id를_그대로_넘긴다() {
        assertThat(caller.cancel(RESERVATIONS)).isEqualTo(CallerAnswer.Done)
        verify(inventoryCommandService).cancelReservations(RESERVATIONS)
        verify(inventoryCommandService, never()).cancelConfirmedReservations(any())

        assertThat(caller.cancelConfirmed(RESERVATIONS)).isEqualTo(CallerAnswer.Done)
        verify(inventoryCommandService).cancelConfirmedReservations(RESERVATIONS)
    }

    @Test
    fun 재고_증가는_요청_키가_있으면_그_키로_한_번만_적용하는_길로_없으면_바로_늘린다() {
        doAnswer { it.getArgument<() -> Unit>(2).invoke() }.whenever(appliedRequestKeyGuard).applyOnce(any(), any(), any())

        assertThat(caller.increase(1L, 3, "key-1")).isEqualTo(CallerAnswer.Done)
        verify(appliedRequestKeyGuard).applyOnce(eq(AppliedRequestOperation.INVENTORY_INCREASE), eq("key-1"), any())
        verify(inventoryCommandService).increaseStock(1L, 3)
    }

    @Test
    fun 요청_키_없는_재고_증가는_바로_늘린다() {
        assertThat(caller.increase(1L, 3, null)).isEqualTo(CallerAnswer.Done)

        verify(inventoryCommandService).increaseStock(1L, 3)
        verifyNoInteractions(appliedRequestKeyGuard)
    }

    private fun allCommands(): List<CallerAnswer> = listOf(
        caller.reserve(ITEMS, requestKey = "key-1"),
        caller.confirm(RESERVATIONS),
        caller.cancel(RESERVATIONS),
        caller.cancelConfirmed(RESERVATIONS),
        caller.increase(1L, 3, "key-1")
    )

    private fun deadlinesSeenByReserve(): MutableList<Long?> {
        val deadlines = CopyOnWriteArrayList<Long?>()
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer {
            deadlines.add(ReserveDeadline.current())
            RESERVED
        }
        return deadlines
    }

    companion object {
        private val ITEMS = listOf(1L to 2, 2L to 3)
        private val RESERVATIONS = listOf("rsv-1", "rsv-2")
        private val RESERVED = mapOf(1L to "rsv-1", 2L to "rsv-2")
    }
}
