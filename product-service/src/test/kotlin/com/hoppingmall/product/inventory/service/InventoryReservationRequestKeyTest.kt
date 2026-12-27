package com.hoppingmall.product.inventory.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.inventory.exception.InvalidReservationRequestKeyException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import com.hoppingmall.product.product.domain.repository.ProductRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.mockito.Mock
import org.mockito.Spy
import org.mockito.Mockito.lenient
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.CacheManager
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.sql.SQLException
import java.util.concurrent.TimeUnit

@ExtendWith(MockitoExtension::class)
abstract class InventoryReservationRequestKeyScenarios {

    @Mock
    protected lateinit var inventoryRepository: InventoryRepository

    @Mock
    private lateinit var inventoryReservationRepository: InventoryReservationRepository

    @Mock
    private lateinit var productRepository: ProductRepository

    @Mock
    protected lateinit var bucketStockService: BucketStockService

    @Mock
    protected lateinit var reservationGate: InventoryReservationGate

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

    private val logs = ListAppender<ILoggingEvent>()
    private val serviceLogger = LoggerFactory.getLogger(InventoryCommandServiceImpl::class.java) as Logger

    protected abstract fun stubReservable(productId: Long, stockQuantity: Int)

    protected abstract fun assertStockTaken(productId: Long, quantity: Int)

    @AfterEach
    fun tearDown() {
        serviceLogger.detachAppender(logs)
    }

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
        logs.start()
        serviceLogger.addAppender(logs)
        lenient().`when`(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
    }

    @Test
    fun 비어_있거나_64자를_넘는_요청_키는_거절하고_예약을_만들지_않는다() {
        listOf("", "  ", "k".repeat(65)).forEach { key ->
            assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), key) }
                .describedAs("key length=%d", key.length)
                .isInstanceOf(InvalidReservationRequestKeyException::class.java)
        }

        verify(inventoryReservationRepository, never()).findByRequestKey(any())
        verify(inventoryReservationRepository, never()).save(any<InventoryReservation>())
    }

    @Test
    fun 같은_요청_키의_예약과_상품_구성이_다르면_INV009로_거절한다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY))
            .thenReturn(listOf(InventoryReservation.create(1L, 1, 600L, KEY)))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1, 2L to 1), KEY) }
            .isInstanceOf(ReservationRequestKeyConflictException::class.java)
            .extracting { (it as ReservationRequestKeyConflictException).errorCode.code }
            .isEqualTo("INV009")
        verify(inventoryReservationRepository, never()).save(any<InventoryReservation>())
    }

    @Test
    fun 같은_요청_키의_예약이_확정됐으면_키를_풀고_새로_예약한다() {
        val confirmed = InventoryReservation.create(1L, 2, 600L, KEY).apply { status = ReservationStatus.CONFIRMED }
        ReflectionTestUtils.setField(confirmed, "id", 7L)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(confirmed))
        stubReservable(1L, 10)

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        assertThat(result.getValue(1L)).isNotEqualTo(confirmed.reservationId)
        assertStockTaken(1L, 2)
        verify(keyedReservationInserter).insert(any())
        verify(inventoryReservationRepository, never()).save(any<InventoryReservation>())
        verify(inventoryReservationRepository).releaseRequestKey(eq(listOf(7L)), eq(KEY), any())
    }

    @Test
    fun 같은_요청_키의_예약이_일부만_확정됐으면_INV009로_거절한다() {
        val confirmed = InventoryReservation.create(1L, 1, 600L, KEY).apply { status = ReservationStatus.CONFIRMED }
        val reserved = InventoryReservation.create(2L, 1, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(confirmed, reserved))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1, 2L to 1), KEY) }
            .isInstanceOf(ReservationRequestKeyConflictException::class.java)
        verify(inventoryReservationRepository, never()).save(any<InventoryReservation>())
    }

    @Test
    fun 유니크_충돌_뒤에도_같은_키의_예약이_보이지_않으면_원래_오류를_다시_던진다() {
        val failure = duplicateKey("uk_reservation_request_product")
        failInsert(failure, afterwards = emptyList())

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(failure)
        assertThat(errorMessages()).singleElement().asString().contains("uk_reservation_request_product")
        assertThat(replayCount()).isZero()
    }

    @Test
    fun 유니크_충돌_뒤_같은_키의_예약을_돌려주면_ERROR_없이_재생으로_센다() {
        val winner = InventoryReservation.create(1L, 1, 600L, KEY)
        failInsert(duplicateKey("uk_reservation_request_product"), afterwards = listOf(winner))

        val result = service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(errorMessages()).isEmpty()
        assertThat(replayCount()).isEqualTo(1.0)
    }

    @Test
    fun 유니크_충돌_뒤_재조회가_실패하면_ERROR를_남기고_재조회_오류를_던진다() {
        val lookupFailure = IllegalStateException("lookup failed")
        failInsert(duplicateKey("uk_reservation_request_product"), afterwards = emptyList())
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList()).thenThrow(lookupFailure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(lookupFailure)
        assertThat(errorMessages()).hasSize(1)
        assertThat(replayCount()).isZero()
    }

    @Test
    fun 다른_제약_위반은_같은_키의_예약을_돌려줘도_재생_충돌로_세지_않는다() {
        failInsert(duplicateKey("idx_reservation_id"), afterwards = listOf(InventoryReservation.create(1L, 1, 600L, KEY)))

        service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(replayCount()).isZero()
    }

    @Test
    fun 요청_키_예약이_교착으로_롤백되면_트랜잭션을_다시_해_먼저_커밋된_예약을_돌려주고_재시도로_센다() {
        val winner = InventoryReservation.create(1L, 1, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), listOf(winner))
        stubReservable(1L, 10)
        whenever(keyedReservationInserter.insert(any())).thenThrow(deadlock())

        val result = service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(deadlockRetryCount()).isEqualTo(1.0)
        assertThat(errorMessages()).isEmpty()
        verify(transactionManager, times(2)).getTransaction(any())
    }

    @Test
    fun 교착이_세_번_이어지면_더_하지_않고_교착_오류를_던진다() {
        val failure = deadlock()
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        stubReservable(1L, 10)
        whenever(keyedReservationInserter.insert(any())).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(failure)
        assertThat(deadlockRetryCount()).isEqualTo(2.0)
        verify(keyedReservationInserter, times(3)).insert(any())
    }

    @Test
    fun 교착이_아닌_잠금_실패는_다시_하지_않는다() {
        val failure = CannotAcquireLockException("insert", SQLException("Lock wait timeout exceeded", "40001", 1205))
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        stubReservable(1L, 10)
        whenever(keyedReservationInserter.insert(any())).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(failure)
        assertThat(deadlockRetryCount()).isZero()
        verify(keyedReservationInserter, times(1)).insert(any())
    }

    @Test
    fun 요청_키_예약에서_버킷_탐색이_소진되면_트랜잭션을_롤백하고_전체_잠금으로_새_트랜잭션에서_다시_예약한다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(bucketStockService.reserve(eq(1L), eq(2), any())).thenThrow(BucketWalkExhaustedException(1L))

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        val inserted = argumentCaptor<InventoryReservation>()
        verify(keyedReservationInserter).insert(inserted.capture())
        assertThat(result).containsExactlyEntriesOf(mapOf(1L to inserted.firstValue.reservationId))
        assertThat(inserted.firstValue.requestKey).isEqualTo(KEY)
        verify(bucketStockService).recordRestart()
        verify(bucketStockService).reserveLockingAll(1L, 2)
        verify(transactionManager, times(2)).getTransaction(any())
        verify(transactionManager).rollback(any())
        verify(transactionManager).commit(any())
        inOrder(transactionManager, bucketStockService, keyedReservationInserter) {
            verify(transactionManager).getTransaction(any())
            verify(bucketStockService).reserve(eq(1L), eq(2), any())
            verify(transactionManager).rollback(any())
            verify(bucketStockService).recordRestart()
            verify(transactionManager).getTransaction(any())
            verify(bucketStockService).reserveLockingAll(1L, 2)
            verify(keyedReservationInserter).insert(any())
            verify(transactionManager).commit(any())
        }
    }

    private fun deadlock() =
        CannotAcquireLockException("insert", SQLException("Deadlock found when trying to get lock", "40001", 1213))

    private fun deadlockRetryCount() =
        meterRegistry.get("inventory.reserve.retried").tag("reason", "deadlock").counter().count()

    private fun failInsert(failure: DataIntegrityViolationException, afterwards: List<InventoryReservation>) {
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), afterwards)
        stubReservable(1L, 10)
        whenever(keyedReservationInserter.insert(any())).thenThrow(failure)
    }

    private fun duplicateKey(constraint: String) =
        DuplicateKeyException("insert", SQLException("Duplicate entry 'x' for key 'inventory_reservations.$constraint'", "23000", 1062))

    private fun errorMessages() = logs.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    private fun replayCount() =
        meterRegistry.get("inventory.reserve.replayed").tag("reason", "key_conflict").counter().count()

    companion object {
        private const val KEY = "order-attempt-1"
    }
}

@DisplayName("bucket 모드 InventoryCommandServiceImpl 예약 요청 키")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BucketInventoryReservationRequestKeyTest : InventoryReservationRequestKeyScenarios() {

    @BeforeEach
    fun bucketMode() {
        lenient().`when`(reservationGate.withPermits<Any>(any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[2] as () -> Any).invoke()
        }
    }

    override fun stubReservable(productId: Long, stockQuantity: Int) = Unit

    override fun assertStockTaken(productId: Long, quantity: Int) {
        verify(bucketStockService).reserve(eq(productId), eq(quantity), any())
        verify(inventoryRepository, never()).findByProductIdForUpdate(any())
    }
}
