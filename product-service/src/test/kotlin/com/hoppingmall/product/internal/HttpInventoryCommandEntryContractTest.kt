package com.hoppingmall.product.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

@DisplayName("HTTP로 받는 재고 명령이 지키는 약속")
class HttpInventoryCommandEntryContractTest : InventoryCommandEntryContract() {

    override val caller = HttpInventoryCommandCaller(inventoryCommandService, appliedRequestKeyGuard)

    @Test
    fun 예약_요청_키가_없으면_키_없이_예약한다() {
        whenever(inventoryCommandService.batchReserveStock(ITEMS)).thenReturn(mapOf(1L to "rsv-3"))

        assertThat(caller.reserve(ITEMS)).isEqualTo(CallerAnswer.Reserved(mapOf(1L to "rsv-3")))
    }

    @Test
    fun 요청_키_없는_재고_증가는_바로_늘린다() {
        assertThat(caller.increase(1L, 3, null)).isEqualTo(CallerAnswer.Done)

        verify(inventoryCommandService).increaseStock(1L, 3)
        verifyNoInteractions(appliedRequestKeyGuard)
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 거절_코드마다_주문_쪽_어댑터가_갈라_보는_상태로_답한다(refusal: Refusal) {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw refusal.exception() }

        val status = caller.send("batch-reserve", listOf(mapOf("product_id" to 1, "quantity" to 1)), listOf("X-Reservation-Request-Key" to "key-1")).status

        assertThat(status).isEqualTo(
            when (refusal) {
                Refusal.BUSY, Refusal.BUDGET_EXCEEDED -> 429
                Refusal.REQUEST_KEY_REUSED, Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> 409
                Refusal.INVENTORY_NOT_FOUND -> 404
                Refusal.SOLD_OUT, Refusal.INVALID_QUANTITY, Refusal.INVALID_STOCK_CHANGE_QUANTITY,
                Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_INCREASE_KEY -> 400
            }
        )
    }
}
