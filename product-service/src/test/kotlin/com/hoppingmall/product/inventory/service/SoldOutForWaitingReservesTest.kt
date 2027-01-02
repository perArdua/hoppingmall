package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.service.InventoryReservationGate.Answer
import com.hoppingmall.product.inventory.service.InventoryReservationGate.Turn
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.dao.QueryTimeoutException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus

@DisplayName("재고가 모자랄 때 줄에서 기다리는 예약에 알리기")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SoldOutForWaitingReservesTest {

    private val gate = InventoryReservationGate(SimpleMeterRegistry(), 1, 0)
    private val attempt: InventoryReservationAttempt = mock()
    private val bucketStockService: BucketStockService = mock()
    private val reservations: InventoryReservationRepository = mock()
    private val transactionManager = mock<PlatformTransactionManager> { on { getTransaction(any()) } doReturn SimpleTransactionStatus() }
    private val reservation = InventoryRequestKeyReservation(
        reservations, gate, attempt, bucketStockService, SimpleMeterRegistry(), transactionManager
    )
    private val soldOut = InventoryInsufficientStockException()

    @BeforeEach
    fun setUp() {
        whenever(attempt.inReserveTransaction<Any>(any())).thenAnswer { throw soldOut }
    }

    @Test
    fun 재고가_모자란_예약이_끝나면_남은_재고로_살_수_없는_예약만_줄에서_재고_부족을_듣는다() {
        whenever(bucketStockService.committedStocks(argThat { toSet() == setOf(1L, 2L) })).thenReturn(mapOf(1L to 2L, 2L to 0L))
        val holder = gate.lineUp(mapOf(1L to 9))
        val fits = gate.lineUp(mapOf(1L to 2))
        val tooMany = gate.lineUp(mapOf(1L to 3))
        val otherIsGone = gate.lineUp(mapOf(1L to 1, 2L to 1))

        assertThatThrownBy { gate.usingTurn(holder) { reservation.reserve(listOf(1L to 9), "key-1") } }.isSameAs(soldOut)

        assertThat(answers(fits, tooMany, otherIsGone)).containsExactly(null, Answer.SOLD_OUT, Answer.SOLD_OUT)
    }

    @Test
    fun 재고를_읽는_사이에_줄을_선_예약에는_그_전의_재고로_재고_부족이라고_하지_않는다() {
        val holder = gate.lineUp(mapOf(1L to 9))
        val before = gate.lineUp(mapOf(1L to 1))
        lateinit var arrivedLater: Turn
        whenever(bucketStockService.committedStocks(any())).thenAnswer {
            arrivedLater = gate.lineUp(mapOf(1L to 1))
            mapOf(1L to 0L)
        }

        assertThatThrownBy { gate.usingTurn(holder) { reservation.reserve(listOf(1L to 9), "key-1") } }.isSameAs(soldOut)

        assertThat(answers(before, arrivedLater)).containsExactly(Answer.SOLD_OUT, null)
    }

    @Test
    fun 기다리는_예약이_없으면_재고를_더_읽지_않는다() {
        assertThatThrownBy { reservation.reserve(listOf(1L to 9), "key-1") }.isSameAs(soldOut)

        verify(bucketStockService, never()).committedStocks(any())
    }

    @Test
    fun 재고를_읽지_못하면_기다리는_예약은_줄에_남고_부른_예약은_재고_부족으로_끝난다() {
        whenever(bucketStockService.committedStocks(any())).thenThrow(QueryTimeoutException("늦음"))
        val holder = gate.lineUp(mapOf(1L to 9))
        gate.lineUp(mapOf(1L to 1))

        assertThatThrownBy { gate.usingTurn(holder) { reservation.reserve(listOf(1L to 9), "key-1") } }.isSameAs(soldOut)

        assertThat(gate.waiting()).isEqualTo(1)
    }

    private fun answers(vararg turns: Turn): List<Answer?> = runBlocking { turns.map { gate.await(it, 0) } }
}
