package com.hoppingmall.product.inventory.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.domain.repository.KeyedReservationInserter
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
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
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito.lenient
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.CacheManager
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.sql.SQLException

@DisplayName("InventoryCommandServiceImpl 예약 요청 키의 재생과 충돌 판단")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class InventoryReservationRequestKeyReplayTest {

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

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    private val meterRegistry: MeterRegistry = SimpleMeterRegistry()

    private lateinit var service: InventoryCommandServiceImpl

    private val logs = ListAppender<ILoggingEvent>()
    private val serviceLogger = LoggerFactory.getLogger(InventoryCommandServiceImpl::class.java) as Logger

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
        service = InventoryCommandServiceImpl(
            inventoryRepository,
            inventoryReservationRepository,
            productRepository,
            bucketStockService,
            reservationGate,
            inventoryCacheEvictor,
            reservationAttempt,
            meterRegistry,
            transactionManager
        )
        logs.start()
        serviceLogger.addAppender(logs)
        lenient().`when`(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
        lenient().`when`(reservationGate.withPermits<Any>(any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[2] as () -> Any).invoke()
        }
    }

    @AfterEach
    fun tearDown() {
        serviceLogger.detachAppender(logs)
        logs.stop()
    }

    @Test
    fun 재고가_부족해도_같은_요청_키의_진행_중_예약이_있으면_시도를_롤백한_뒤_따로_조회해_그_예약을_돌려준다() {
        val winner = InventoryReservation.create(1L, 2, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), listOf(winner))
        whenever(bucketStockService.reserve(eq(1L), eq(2), any())).thenThrow(InventoryInsufficientStockException())

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(infoMessages()).containsExactly("재고 부족 뒤 같은 요청 키의 진행 중 예약을 돌려줌: requestKey=$KEY, count=1")
        verify(transactionManager, times(2)).getTransaction(any())
        verify(transactionManager).rollback(any())
        verify(transactionManager).commit(any())
        verify(keyedReservationInserter, never()).insert(any())
    }

    @Test
    fun 재고가_부족하고_같은_요청_키의_진행_중_예약이_없으면_재고_부족_예외를_그대로_던진다() {
        val failure = InventoryInsufficientStockException()
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(bucketStockService.reserve(eq(1L), eq(2), any())).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }.isSameAs(failure)
        verify(inventoryReservationRepository, times(2)).findByRequestKey(KEY)
        assertThat(infoMessages()).isEmpty()
    }

    @Test
    fun 요청_키와_무관한_제약_위반_뒤_같은_키의_예약이_없으면_ERROR_없이_원래_오류를_던진다() {
        val failure = DuplicateKeyException(
            "insert",
            SQLException("Duplicate entry 'x' for key 'inventory_reservations.idx_reservation_id'", "23000", 1062)
        )
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(keyedReservationInserter.insert(any())).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(failure)
        assertThat(errorMessages()).isEmpty()
        assertThat(keyConflictReplayCount()).isZero()
    }

    @Test
    fun 같은_요청_키의_예약과_수량이_다르면_INV009로_거절하고_차감하지_않는다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY))
            .thenReturn(listOf(InventoryReservation.create(1L, 1, 600L, KEY)))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }
            .isInstanceOf(ReservationRequestKeyConflictException::class.java)
            .extracting { (it as ReservationRequestKeyConflictException).errorCode.code }
            .isEqualTo("INV009")
        verify(bucketStockService, never()).reserve(any(), any(), any())
    }

    @Test
    fun 같은_요청_키의_예약과_상품_수는_같아도_상품이_다르면_INV009로_거절하고_차감하지_않는다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY))
            .thenReturn(listOf(InventoryReservation.create(1L, 1, 600L, KEY)))

        assertThatThrownBy { service.batchReserveStock(listOf(2L to 1), KEY) }
            .isInstanceOf(ReservationRequestKeyConflictException::class.java)
            .extracting { (it as ReservationRequestKeyConflictException).errorCode.code }
            .isEqualTo("INV009")
        verify(bucketStockService, never()).reserve(any(), any(), any())
    }

    private fun infoMessages() = logs.list.filter { it.level == Level.INFO }.map { it.formattedMessage }

    private fun errorMessages() = logs.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    private fun keyConflictReplayCount() =
        meterRegistry.get("inventory.reserve.replayed").tag("reason", "key_conflict").counter().count()

    companion object {
        private const val KEY = "order-attempt-1"
    }
}
