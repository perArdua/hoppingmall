package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@DisplayName("예약 한 번의 시도")
@DisplayNameGeneration(ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class InventoryReservationAttemptTest {

    @Mock
    private lateinit var inventoryReservationRepository: InventoryReservationRepository

    @Mock
    private lateinit var keyedReservationInserter: KeyedReservationInserter

    @Mock
    private lateinit var bucketStockService: BucketStockService

    @Mock
    private lateinit var inventoryCacheEvictor: InventoryCacheEvictor

    @Mock
    private lateinit var asyncCacheEvictor: InventoryCacheAsyncEvictor

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    @InjectMocks
    private lateinit var attempt: InventoryReservationAttempt

    @AfterEach
    fun tearDown() {
        ReserveDeadline.clear()
    }

    @Test
    fun 기한이_있는_예약의_만료_시각은_기한에_10초를_더한_시각이다() {
        val deadline = System.currentTimeMillis() + 60_000
        ReserveDeadline.set(deadline)

        val reservationId = attempt.reserveOne(1L, 3, false)

        val saved = argumentCaptor<InventoryReservation>()
        verify(inventoryReservationRepository).save(saved.capture())
        assertThat(saved.firstValue.reservationId).isEqualTo(reservationId)
        assertThat(saved.firstValue.expiresAt).isEqualTo(expiryOf(deadline))
        assertThat(saved.firstValue.requestKey).isNull()
    }

    @Test
    fun 기한이_있는_요청_키_예약도_만료_시각은_기한에_10초를_더한_시각이고_요청_키를_담아_넣는다() {
        val deadline = System.currentTimeMillis() + 60_000
        ReserveDeadline.set(deadline)

        attempt.reserveOne(1L, 3, false, "order-1")

        val inserted = argumentCaptor<InventoryReservation>()
        verify(keyedReservationInserter).insert(inserted.capture())
        assertThat(inserted.firstValue.expiresAt).isEqualTo(expiryOf(deadline))
        assertThat(inserted.firstValue.requestKey).isEqualTo("order-1")
        verify(inventoryReservationRepository, never()).save(any<InventoryReservation>())
    }

    @Test
    fun 기한이_없는_예약의_만료_시각은_생성_시각에_설정한_TTL을_더한_시각이다() {
        ReflectionTestUtils.setField(attempt, "ttlSeconds", 30L)

        attempt.reserveOne(1L, 3, false)

        val saved = argumentCaptor<InventoryReservation>()
        verify(inventoryReservationRepository).save(saved.capture())
        assertThat(saved.firstValue.expiresAt).isEqualTo(saved.firstValue.createdAt.plusSeconds(30))
    }

    @Test
    fun 묶음_예약은_차감과_쓰기를_마친_뒤_기한이_임박했으면_INV006으로_끝나고_캐시_삭제를_등록하지_않는다() {
        ReserveDeadline.set(System.currentTimeMillis() + 100)

        assertThatThrownBy { attempt.batchReserveInTransaction(listOf(1L to 1), false) }
            .isInstanceOf(InventoryBudgetExceededException::class.java)
            .extracting { (it as InventoryBudgetExceededException).errorCode.code }
            .isEqualTo("INV006")
        verify(bucketStockService).reserve(eq(1L), eq(1), any())
        verify(inventoryReservationRepository).save(any<InventoryReservation>())
        verifyNoInteractions(inventoryCacheEvictor)
    }

    @Test
    fun 묶음_예약은_상품_id_순서로_저장한_예약의_id를_상품마다_돌려준다() {
        val result = attempt.batchReserveInTransaction(listOf(2L to 5, 1L to 3), false)

        val saved = argumentCaptor<InventoryReservation>()
        verify(inventoryReservationRepository, times(2)).save(saved.capture())
        assertThat(saved.allValues.map { it.productId to it.quantity }).containsExactly(1L to 3, 2L to 5)
        assertThat(result).containsExactlyEntriesOf(saved.allValues.associate { it.productId to it.reservationId })
    }

    private fun expiryOf(deadline: Long): LocalDateTime =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(deadline + 10_000), ZoneId.systemDefault())
}
