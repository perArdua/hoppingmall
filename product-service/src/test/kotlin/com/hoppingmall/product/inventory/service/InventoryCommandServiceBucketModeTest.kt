package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import com.hoppingmall.product.inventory.dto.request.InventoryInitRequest
import com.hoppingmall.product.inventory.dto.request.InventoryUpdateRequest
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.product.domain.repository.ProductRepository
import com.hoppingmall.product.support.withId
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
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager

@DisplayName("InventoryCommandServiceImpl bucket 모드 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class InventoryCommandServiceBucketModeTest {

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
        lenient().`when`(transactionManager.getTransaction(any())).thenAnswer { SimpleTransactionStatus() }
        lenient().`when`(reservationGate.withPermits<Any>(any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[1] as () -> Any).invoke()
        }
        lenient().`when`(inventoryReservationRepository.save(any<InventoryReservation>())).thenAnswer { it.arguments[0] }
        val field = InventoryReservationAttempt::class.java.getDeclaredField("ttlSeconds")
        field.isAccessible = true
        field.set(reservationAttempt, 600L)
    }

    @Test
    fun 예약은_세마포어_안에서_버킷_탐색으로_차감하고_재고_행을_잠그지_않는다() {
        val reservationId = service.reserveStock(1L, 2)

        verify(reservationGate).withPermits<Any>(eq(listOf(1L)), any())
        verify(bucketStockService).reserve(eq(1L), eq(2), eq(reservationId))
        verify(bucketStockService, never()).reserveLockingAll(any(), any())
        verify(bucketStockService, never()).recordRestart()
        verify(inventoryRepository, never()).findByProductIdForUpdate(any())
        verify(transactionManager, times(1)).getTransaction(any())
    }

    @Test
    fun 세마포어가_가득_차면_트랜잭션을_시작하지_않고_429를_던진다() {
        whenever(reservationGate.withPermits<Any>(any(), any())).thenThrow(InventoryBusyException())

        assertThatThrownBy { service.reserveStock(1L, 1) }
            .isInstanceOf(InventoryBusyException::class.java)
        verify(transactionManager, never()).getTransaction(any())
    }

    @Test
    fun 배치_예약은_모든_상품의_허가를_얻은_뒤에_트랜잭션을_시작한다() {
        service.batchReserveStock(listOf(2L to 1, 1L to 3))

        verify(reservationGate).withPermits<Any>(eq(listOf(2L, 1L)), any())
    }

    @Test
    fun 배치_예약은_상품_수와_상관없이_자기_트랜잭션_하나를_열어_커밋한다() {
        service.batchReserveStock(listOf(2L to 5, 1L to 3))

        verify(bucketStockService).reserve(eq(1L), eq(3), any())
        verify(bucketStockService).reserve(eq(2L), eq(5), any())
        verify(transactionManager).getTransaction(any())
        verify(transactionManager).commit(any())
        verify(transactionManager, never()).rollback(any())
    }

    @Test
    fun 단건_예약은_자기_트랜잭션_하나를_열어_커밋한다() {
        val reservationId = service.reserveStock(1L, 3)

        assertThat(reservationId).isNotBlank()
        verify(bucketStockService).reserve(eq(1L), eq(3), eq(reservationId))
        verify(transactionManager).getTransaction(any())
        verify(transactionManager).commit(any())
        verify(transactionManager, never()).rollback(any())
    }

    @Test
    fun 배치_예약이_실패하면_재고_캐시를_지우지_않는다() {
        lenient().`when`(bucketStockService.reserve(eq(2L), eq(5), any())).thenThrow(BucketWalkExhaustedException(2L))
        lenient().`when`(bucketStockService.reserveLockingAll(2L, 5)).thenThrow(InventoryInsufficientStockException())

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 3, 2L to 5)) }
            .isInstanceOf(InventoryInsufficientStockException::class.java)

        verify(cacheManagerProvider, never()).getIfAvailable()
        verify(transactionManager, times(2)).rollback(any())
        verify(transactionManager, never()).commit(any())
    }

    @Test
    fun 캐시_매니저가_없어도_배치_예약은_성공한다() {
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(null)

        val result = service.batchReserveStock(listOf(1L to 3))

        assertThat(result).containsOnlyKeys(1L)
        verify(cacheManagerProvider).getIfAvailable()
        verify(transactionManager).commit(any())
    }

    @Test
    fun 탐색이_소진되면_트랜잭션을_롤백하고_전체_잠금으로_한_번_다시_실행한다() {
        whenever(bucketStockService.reserve(eq(1L), eq(1), any())).thenThrow(BucketWalkExhaustedException(1L))

        service.reserveStock(1L, 1)

        verify(transactionManager, times(2)).getTransaction(any())
        verify(transactionManager).rollback(any())
        verify(transactionManager).commit(any())
        verify(bucketStockService).recordRestart()
        verify(bucketStockService).reserveLockingAll(1L, 1)
    }

    @Test
    fun 재실행도_부족하면_재고_부족_예외가_그대로_나간다() {
        whenever(bucketStockService.reserve(eq(1L), eq(1), any())).thenThrow(BucketWalkExhaustedException(1L))
        whenever(bucketStockService.reserveLockingAll(1L, 1)).thenThrow(InventoryInsufficientStockException())

        assertThatThrownBy { service.reserveStock(1L, 1) }
            .isInstanceOf(InventoryInsufficientStockException::class.java)
        verify(bucketStockService, times(1)).reserveLockingAll(1L, 1)
        verify(bucketStockService, times(1)).recordRestart()
        verify(transactionManager, times(2)).rollback(any())
    }

    @Test
    fun 배치는_productId_오름차순으로_예약하고_재실행은_전_상품을_전체_잠금으로_한다() {
        lenient().`when`(bucketStockService.reserve(eq(2L), eq(1), any())).thenThrow(BucketWalkExhaustedException(2L))

        val result = service.batchReserveStock(listOf(2L to 1, 1L to 3))

        assertThat(result.keys).containsExactly(1L, 2L)
        inOrder(bucketStockService) {
            verify(bucketStockService).reserve(eq(1L), eq(3), any())
            verify(bucketStockService).reserve(eq(2L), eq(1), any())
            verify(bucketStockService).reserveLockingAll(1L, 3)
            verify(bucketStockService).reserveLockingAll(2L, 1)
        }
    }

    @Test
    fun 배치_실패_시_bucket_모드는_보상_취소를_하지_않는다() {
        lenient().`when`(bucketStockService.reserve(eq(2L), eq(1), any())).thenThrow(BucketWalkExhaustedException(2L))
        lenient().`when`(bucketStockService.reserveLockingAll(2L, 1)).thenThrow(InventoryInsufficientStockException())

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1, 2L to 1)) }
            .isInstanceOf(InventoryInsufficientStockException::class.java)
        verify(inventoryReservationRepository, never()).lockCancellable(any())
        verify(inventoryReservationRepository, never()).cancelByIds(any(), any())
        verify(bucketStockService, never()).restore(any(), any())
    }

    @Test
    fun 배치_성공_시_캐시를_비운다() {
        val cacheManager = mock<CacheManager>()
        val cache = mock<Cache>()
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(cacheManager)
        whenever(cacheManager.getCache("inventory")).thenReturn(cache)

        service.batchReserveStock(listOf(1L to 1))

        verify(cache).evict(1L)
    }

    @Test
    fun 배치_예약의_캐시_삭제는_커밋_뒤_실행기에_넘기고_직접_지우지_않는다() {
        val cacheManager = mock<CacheManager>()
        val cache = mock<Cache>()
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(cacheManager)
        whenever(cacheManager.getCache("inventory")).thenReturn(cache)
        TransactionSynchronizationManager.initSynchronization()
        try {
            service.batchReserveStock(listOf(1L to 1))

            verify(asyncEvictor, never()).submit(any())

            TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }

        verify(asyncEvictor).submit(argThat { toList() == listOf(1L) })
        verify(cache, never()).evict(any())
    }

    @Test
    fun 예약_취소의_캐시_삭제는_실행기에_넘기지_않고_직접_한다() {
        val cacheManager = mock<CacheManager>()
        val cache = mock<Cache>()
        whenever(cacheManagerProvider.getIfAvailable()).thenReturn(cacheManager)
        whenever(cacheManager.getCache("inventory")).thenReturn(cache)
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf("r1"))).thenReturn(listOf(11L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(11L))).thenReturn(listOf(arrayOf<Any>(11L, 1L, 2)))

        runAfterCommit { service.cancelReservation("r1") }

        verify(cache).evict(1L)
        verify(asyncEvictor, never()).submit(any())
    }

    private fun runAfterCommit(block: () -> Unit) {
        TransactionSynchronizationManager.initSynchronization()
        try {
            block()
            TransactionSynchronizationManager.getSynchronizations().forEach { it.afterCommit() }
        } finally {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun 재고_초기화는_버킷도_만든다() {
        whenever(productRepository.existsById(1L)).thenReturn(true)
        whenever(inventoryRepository.existsByProductId(1L)).thenReturn(false)
        whenever(inventoryRepository.save(any<Inventory>())).thenAnswer { (it.arguments[0] as Inventory).withId(1L) }

        service.initStock(InventoryInitRequest(productId = 1L, stockQuantity = 16))

        verify(bucketStockService).initBuckets(1L, 16)
    }

    @Test
    fun 재고_변경은_버킷을_다시_나눈다() {
        whenever(inventoryRepository.findByProductIdForUpdate(1L)).thenReturn(Inventory.create(1L, 5).withId(1L))

        whenever(bucketStockService.replaceTotal(1L, 5, 9)).thenReturn(true)

        service.updateStock(1L, InventoryUpdateRequest(stockQuantity = 9, expectedStockQuantity = 5))

        verify(bucketStockService).replaceTotal(1L, 5, 9)
    }

    @Test
    fun 직접_차감과_증가는_버킷으로_한다() {
        service.decreaseStock(1L, 2)
        service.increaseStock(1L, 3)

        verify(bucketStockService).decrease(1L, 2)
        verify(bucketStockService).restore(1L, 3)
        verify(inventoryRepository, never()).findByProductIdForUpdate(any())
    }

    @Test
    fun 예약_취소는_버킷에_복구한다() {
        val reservation = InventoryReservation.create(1L, 2, 600)
        val row = arrayOf<Any>(1L, 1L, 2)
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf(reservation.reservationId))).thenReturn(listOf(1L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(1L))).thenReturn(listOf(row))

        service.cancelReservation(reservation.reservationId)

        verify(bucketStockService).restore(1L, 2)
        verifyNoInteractions(inventoryRepository)
    }

    @Test
    fun 일괄_취소는_상품별_합계를_버킷에_복구한다() {
        val rows = listOf(
            arrayOf<Any>(1L, 2L, 1),
            arrayOf<Any>(2L, 1L, 2),
            arrayOf<Any>(3L, 2L, 3)
        )
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf("rsv-1", "rsv-2", "rsv-3"))).thenReturn(listOf(1L, 2L, 3L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(1L, 2L, 3L))).thenReturn(rows)

        service.cancelReservations(listOf("rsv-1", "rsv-2", "rsv-3"))

        inOrder(bucketStockService) {
            verify(bucketStockService).restore(1L, 2)
            verify(bucketStockService).restore(2L, 4)
        }
        verifyNoInteractions(inventoryRepository)
    }

    @Test
    fun 잠근_시점에_취소할_수_있던_예약의_수량만_버킷에_복구한다() {
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf("rsv-1", "rsv-2", "rsv-3"))).thenReturn(listOf(10L, 11L, 12L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(10L, 11L, 12L)))
            .thenReturn(listOf(arrayOf<Any>(10L, 1L, 3), arrayOf<Any>(12L, 1L, 4)))

        service.cancelReservations(listOf("rsv-1", "rsv-2", "rsv-3"))

        verify(inventoryReservationRepository).cancelByIds(eq(listOf(10L, 12L)), any())
        verify(bucketStockService).restore(1L, 7)
        verify(bucketStockService, times(1)).restore(any(), any())
    }

    @Test
    fun 잠글_수_있는_예약이_없으면_취소를_건너뛰고_버킷을_복구하지_않는다() {
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf("rsv-1", "rsv-2"))).thenReturn(listOf(10L, 11L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(10L, 11L))).thenReturn(emptyList())

        service.cancelReservations(listOf("rsv-1", "rsv-2"))

        verify(inventoryReservationRepository, never()).cancelByIds(any(), any())
        verify(bucketStockService, never()).restore(any(), any())
    }

    @Test
    fun 예약_취소는_예약_행을_잠근_뒤_상태를_바꾸고_버킷을_잠가_복구한다() {
        whenever(inventoryReservationRepository.findIdsByReservationIdIn(listOf("rsv-1"))).thenReturn(listOf(10L))
        whenever(inventoryReservationRepository.lockCancellable(listOf(10L))).thenReturn(listOf(arrayOf<Any>(10L, 1L, 5)))

        service.cancelReservation("rsv-1")

        val order = inOrder(inventoryReservationRepository, bucketStockService)
        order.verify(inventoryReservationRepository).lockCancellable(listOf(10L))
        order.verify(inventoryReservationRepository).cancelByIds(eq(listOf(10L)), any())
        order.verify(bucketStockService).restore(1L, 5)
    }

    @Test
    fun 확정_부분_실패_시_예외를_던지고_버킷을_복구하지_않는다() {
        val first = InventoryReservation.create(1L, 2, 600)
        val second = InventoryReservation.create(2L, 1, 600)
        val ids = listOf(first.reservationId, second.reservationId)

        whenever(inventoryReservationRepository.findIdsByReservationIdIn(ids)).thenReturn(listOf(1L, 2L))
        whenever(
            inventoryReservationRepository.batchConfirmByCas(
                eq(listOf(1L, 2L)),
                eq(listOf("RESERVED", "CLAIMED")),
                any()
            )
        ).thenReturn(1)
        whenever(inventoryReservationRepository.lockByIds(listOf(1L, 2L)))
            .thenReturn(listOf(arrayOf<Any>(1L, 2, "CONFIRMED"), arrayOf<Any>(2L, 1, "EXPIRED")))

        assertThatThrownBy { service.confirmReservations(ids) }
            .isInstanceOf(ReservationConfirmFailedException::class.java)
        verify(bucketStockService, never()).restore(any(), any())
    }

    @Test
    fun 요청_키가_있는_예약은_요청_키와_함께_허가를_얻는다() {
        whenever(reservationGate.withPermits<Any>(any(), eq("key-1"), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[2] as () -> Any).invoke()
        }
        whenever(inventoryReservationRepository.findByRequestKey("key-1")).thenReturn(emptyList())

        val result = service.batchReserveStock(listOf(1L to 1), "key-1")

        assertThat(result).containsOnlyKeys(1L)
        verify(reservationGate).withPermits<Any>(eq(listOf(1L)), eq("key-1"), any())
        verify(reservationGate, never()).awaitInFlight(any(), any())
    }

    @Test
    fun 허가를_못_얻은_요청_키_예약은_같은_키가_끝나길_기다렸다가_진행_중_예약을_돌려주고_재생으로_센다() {
        val inFlight = InventoryReservation.create(1L, 2, 600L, "key-1")
        whenever(reservationGate.withPermits<Any>(any(), eq("key-1"), any())).thenThrow(InventoryBusyException())
        whenever(inventoryReservationRepository.findByRequestKey("key-1")).thenReturn(listOf(inFlight))

        val result = service.batchReserveStock(listOf(1L to 2), "key-1")

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to inFlight.reservationId))
        verify(reservationGate).awaitInFlight("key-1", 2_000L)
        assertThat(meterRegistry.counter("inventory.reserve.replayed", "reason", "busy").count()).isEqualTo(1.0)
    }

    @Test
    fun 허가를_못_얻었고_같은_키의_진행_중_예약이_없으면_429를_그대로_던진다() {
        val busy = InventoryBusyException()
        whenever(reservationGate.withPermits<Any>(any(), eq("key-1"), any())).thenThrow(busy)
        whenever(inventoryReservationRepository.findByRequestKey("key-1")).thenReturn(emptyList())

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), "key-1") }.isSameAs(busy)
        assertThat(meterRegistry.counter("inventory.reserve.replayed", "reason", "busy").count()).isZero()
    }

    @Test
    fun 허가를_못_얻었고_같은_키의_예약이_이미_확정됐으면_429를_그대로_던진다() {
        val busy = InventoryBusyException()
        val confirmed = InventoryReservation.create(1L, 2, 600L, "key-1").apply { status = ReservationStatus.CONFIRMED }
        whenever(reservationGate.withPermits<Any>(any(), eq("key-1"), any())).thenThrow(busy)
        whenever(inventoryReservationRepository.findByRequestKey("key-1")).thenReturn(listOf(confirmed))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), "key-1") }.isSameAs(busy)
    }

    @Test
    fun 예약_기한이_있으면_같은_키를_기다리는_시간을_기한_안으로_줄인다() {
        whenever(reservationGate.withPermits<Any>(any(), eq("key-1"), any())).thenThrow(InventoryBusyException())
        whenever(inventoryReservationRepository.findByRequestKey("key-1")).thenReturn(emptyList())
        ReserveDeadline.set(System.currentTimeMillis() + 1_000)
        try {
            assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), "key-1") }
                .isInstanceOf(InventoryBusyException::class.java)
        } finally {
            ReserveDeadline.clear()
        }

        val waitMs = argumentCaptor<Long>()
        verify(reservationGate).awaitInFlight(eq("key-1"), waitMs.capture())
        assertThat(waitMs.firstValue).isBetween(1L, 1_000L - ReserveDeadline.MARGIN_MS)
    }
}
