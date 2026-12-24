package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import org.assertj.core.api.Assertions.assertThat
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
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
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

    private fun expiryOf(deadline: Long): LocalDateTime =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(deadline + 10_000), ZoneId.systemDefault())
}
