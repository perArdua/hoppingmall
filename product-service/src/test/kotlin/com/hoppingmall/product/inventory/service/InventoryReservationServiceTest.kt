package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.product.domain.repository.ProductRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Spy
import org.mockito.Mockito.lenient
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.CacheManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus

@DisplayName("InventoryCommandServiceImpl")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class InventoryReservationServiceTest {

    @Mock
    private lateinit var inventoryRepository: InventoryRepository

    @Mock
    private lateinit var inventoryReservationRepository: InventoryReservationRepository

    @Mock
    private lateinit var productRepository: ProductRepository

    @Mock
    private lateinit var bucketStockService: BucketStockService

    @Mock
    private lateinit var reservationGate: InventoryReservationGate

    @Mock
    private lateinit var cacheManagerProvider: ObjectProvider<CacheManager>

    @Mock
    private lateinit var asyncEvictor: InventoryCacheAsyncEvictor

    @Mock
    private lateinit var keyedReservationInserter: KeyedReservationInserter

    @Spy
    private val meterRegistry: MeterRegistry = SimpleMeterRegistry()

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    private lateinit var service: InventoryCommandServiceImpl

    @BeforeEach
    fun setUp() {
        val inventoryCacheEvictor = InventoryCacheEvictor(cacheManagerProvider)
        val reservationAttempt = InventoryReservationAttempt(
            inventoryReservationRepository,
            keyedReservationInserter,
            bucketStockService,
            inventoryCacheEvictor,
            asyncEvictor,
            transactionManager
        )
        val requestKeyReservation = InventoryRequestKeyReservation(
            inventoryReservationRepository,
            reservationGate,
            reservationAttempt,
            bucketStockService,
            meterRegistry,
            transactionManager
        )
        service = InventoryCommandServiceImpl(
            inventoryRepository,
            inventoryReservationRepository,
            productRepository,
            bucketStockService,
            reservationGate,
            inventoryCacheEvictor,
            reservationAttempt,
            requestKeyReservation,
            InventoryCancelGate(meterRegistry, 4, 2000, 100),
            transactionManager
        )
        lenient().`when`(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
        val field = InventoryReservationAttempt::class.java.getDeclaredField("ttlSeconds")
        field.isAccessible = true
        field.set(reservationAttempt, 600L)
    }

    @Test
    fun 배치_확정_성공_시_true를_반환한다() {
        val reservationIds = listOf("rsv-1", "rsv-2")

        whenever(inventoryReservationRepository.findIdsByReservationIdIn(reservationIds)).thenReturn(listOf(1L, 2L))
        whenever(
            inventoryReservationRepository.batchConfirmByCas(
                ids = eq(listOf(1L, 2L)),
                expectedStatuses = eq(listOf(ReservationStatus.RESERVED, ReservationStatus.CLAIMED)),
                updatedAt = any()
            )
        ).thenReturn(2)

        val result = service.confirmReservations(reservationIds)

        assertThat(result).isTrue()
    }

    @Test
    fun 배치_확정_일부_만료_시_예외를_발생시킨다() {
        val reservationIds = listOf("rsv-1", "rsv-2")

        whenever(inventoryReservationRepository.findIdsByReservationIdIn(reservationIds)).thenReturn(listOf(1L, 2L))
        whenever(
            inventoryReservationRepository.batchConfirmByCas(
                ids = eq(listOf(1L, 2L)),
                expectedStatuses = eq(listOf(ReservationStatus.RESERVED, ReservationStatus.CLAIMED)),
                updatedAt = any()
            )
        ).thenReturn(1)

        assertThatThrownBy { service.confirmReservations(reservationIds) }
            .isInstanceOf(ReservationConfirmFailedException::class.java)
    }

    @Test
    fun 빈_목록_배치_확정_시_true를_반환한다() {
        val result = service.confirmReservations(emptyList())

        assertThat(result).isTrue()
        verify(inventoryReservationRepository, never()).batchConfirmByCas(any(), any(), any())
    }

    @Test
    fun 취소할_수_있는_예약이_없으면_예약_취소는_무시된다() {
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf("rsv-1"))).thenReturn(listOf(10L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(10L))).thenReturn(emptyList())

        service.cancelReservation("rsv-1")

        verify(inventoryReservationRepository, never()).cancelByIds(any(), any())
        verifyNoInteractions(inventoryRepository, bucketStockService)
    }
}
