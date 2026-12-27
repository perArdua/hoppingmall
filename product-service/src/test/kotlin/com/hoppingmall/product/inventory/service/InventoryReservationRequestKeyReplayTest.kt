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
import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.exception.InventoryInsufficientStockException
import com.hoppingmall.product.inventory.exception.InventoryInvalidQuantityException
import com.hoppingmall.product.inventory.exception.ReservationRequestKeyConflictException
import com.hoppingmall.product.product.domain.repository.ProductRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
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
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cache.CacheManager
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DuplicateKeyException
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.sql.SQLException
import java.util.concurrent.TimeUnit

@DisplayName("InventoryCommandServiceImpl 예약 요청 키의 재생과 충돌 판단")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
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
        lenient().`when`(reservationGate.withPermits<Any>(any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[2] as () -> Any).invoke()
        }
    }

    @AfterEach
    fun tearDown() {
        ReserveDeadline.clear()
        serviceLogger.detachAppender(logs)
        logs.stop()
    }

    @Test
    fun 전체_잠금_재실행이_재고_부족으로_끝나도_같은_요청_키의_진행_중_예약이_있으면_두_시도를_롤백한_뒤_따로_조회해_그_예약을_돌려준다() {
        val winner = InventoryReservation.create(1L, 2, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), emptyList(), listOf(winner))
        whenever(bucketStockService.reserve(eq(1L), eq(2), any())).thenThrow(BucketWalkExhaustedException(1L))
        whenever(bucketStockService.reserveLockingAll(1L, 2)).thenThrow(InventoryInsufficientStockException())

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(logs.list.map { it.level to it.formattedMessage })
            .containsExactly(Level.INFO to "재고 부족 뒤 같은 요청 키의 진행 중 예약을 돌려줌: requestKey=$KEY, count=1")
        verify(transactionManager, times(3)).getTransaction(any())
        verify(transactionManager, times(2)).rollback(any())
        verify(transactionManager).commit(any())
        verify(inventoryReservationRepository, times(3)).findByRequestKey(KEY)
        verify(keyedReservationInserter, never()).insert(any())
        inOrder(transactionManager, inventoryReservationRepository, bucketStockService) {
            verify(transactionManager).getTransaction(any())
            verify(inventoryReservationRepository).findByRequestKey(KEY)
            verify(bucketStockService).reserve(eq(1L), eq(2), any())
            verify(transactionManager).rollback(any())
            verify(bucketStockService).recordRestart()
            verify(transactionManager).getTransaction(any())
            verify(inventoryReservationRepository).findByRequestKey(KEY)
            verify(bucketStockService).reserveLockingAll(1L, 2)
            verify(transactionManager).rollback(any())
            verify(transactionManager).getTransaction(any())
            verify(inventoryReservationRepository).findByRequestKey(KEY)
            verify(transactionManager).commit(any())
        }
    }

    @Test
    fun 전체_잠금_재실행이_재고_부족으로_끝나고_같은_요청_키의_진행_중_예약이_없으면_재고_부족_예외를_그대로_던진다() {
        val failure = InventoryInsufficientStockException()
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(bucketStockService.reserve(eq(1L), eq(2), any())).thenThrow(BucketWalkExhaustedException(1L))
        whenever(bucketStockService.reserveLockingAll(1L, 2)).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }.isSameAs(failure)
        verify(inventoryReservationRepository, times(3)).findByRequestKey(KEY)
        verify(transactionManager, times(3)).getTransaction(any())
        verify(transactionManager, times(2)).rollback(any())
        verify(transactionManager).commit(any())
        assertThat(logs.list).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus::class, names = ["CONFIRMED", "CANCELLED", "EXPIRED"])
    fun 재고_부족_뒤_같은_요청_키의_예약이_닫힌_것이면_돌려주지_않고_재고_부족_예외를_그대로_던진다(closed: ReservationStatus) {
        val failure = InventoryInsufficientStockException()
        val old = InventoryReservation.create(1L, 2, 600L, KEY).apply { status = closed }
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), emptyList(), listOf(old))
        whenever(bucketStockService.reserve(eq(1L), eq(2), any())).thenThrow(BucketWalkExhaustedException(1L))
        whenever(bucketStockService.reserveLockingAll(1L, 2)).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }.isSameAs(failure)
        assertThat(logs.list).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus::class, names = ["CONFIRMED", "CANCELLED", "EXPIRED"])
    fun 허가를_못_얻었고_같은_요청_키의_예약이_닫힌_것이면_돌려주지_않고_429를_그대로_던진다(closed: ReservationStatus) {
        val busy = InventoryBusyException()
        val old = InventoryReservation.create(1L, 2, 600L, KEY).apply { status = closed }
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(busy)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(old))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }.isSameAs(busy)
        assertThat(logs.list).isEmpty()
        assertThat(count("inventory.reserve.replayed", "busy")).isZero()
    }

    @Test
    fun 허가를_못_얻었고_같은_요청_키의_예약에_진행_중인_것과_닫힌_것이_섞여_있으면_INV009가_아니라_429를_그대로_던진다() {
        val busy = InventoryBusyException()
        val reserved = InventoryReservation.create(1L, 1, 600L, KEY)
        val cancelled = InventoryReservation.create(2L, 1, 600L, KEY).apply { status = ReservationStatus.CANCELLED }
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(busy)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(reserved, cancelled))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1, 2L to 1), KEY) }.isSameAs(busy)
    }

    @Test
    fun 요청_키_예약의_수량이_0이거나_음수면_INV007로_거절하고_허가를_얻지도_요청_키를_조회하지도_않는다() {
        listOf(0, -1).forEach { quantity ->
            assertThatThrownBy { service.batchReserveStock(listOf(1L to 1, 2L to quantity), KEY) }
                .describedAs("quantity=%d", quantity)
                .isInstanceOf(InventoryInvalidQuantityException::class.java)
                .extracting { (it as InventoryInvalidQuantityException).errorCode.code }
                .isEqualTo("INV007")
        }

        verify(reservationGate, never()).withPermits<Any>(any(), any(), any())
        verify(inventoryReservationRepository, never()).findByRequestKey(any())
    }

    @Test
    fun 요청_키와_무관한_제약_위반_뒤_같은_키의_예약이_없으면_ERROR_없이_원래_오류를_던진다() {
        val failure = duplicateKey("idx_reservation_id")
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(keyedReservationInserter.insert(any())).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(failure)
        assertThat(errorMessages()).isEmpty()
        assertThat(keyConflictReplayCount()).isZero()
    }

    @Test
    fun 요청_키와_무관한_제약_위반_뒤_같은_키의_예약을_돌려줄_때는_로그를_남기지_않고_재생으로_세지_않는다() {
        val winner = InventoryReservation.create(1L, 1, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), listOf(winner))
        whenever(keyedReservationInserter.insert(any())).thenThrow(duplicateKey("idx_reservation_id"))

        val result = service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(logs.list).isEmpty()
        assertThat(count("inventory.reserve.replayed", "key_conflict")).isZero()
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

    @Test
    fun 처음_오는_요청_키는_키를_푸는_갱신_없이_예약한다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        val inserted = argumentCaptor<InventoryReservation>()
        verify(keyedReservationInserter).insert(inserted.capture())
        assertThat(result).containsExactlyEntriesOf(mapOf(1L to inserted.firstValue.reservationId))
        assertThat(inserted.firstValue.requestKey).isEqualTo(KEY)
        assertThat(inserted.firstValue.quantity).isEqualTo(2)
        verify(bucketStockService).reserve(eq(1L), eq(2), eq(inserted.firstValue.reservationId))
        verify(inventoryReservationRepository, never()).releaseRequestKey(any(), any(), any())
    }

    @Test
    fun 요청_키는_64자까지_받는다() {
        val key = "k".repeat(64)
        whenever(inventoryReservationRepository.findByRequestKey(key)).thenReturn(emptyList())

        val result = service.batchReserveStock(listOf(1L to 1), key)

        assertThat(result).containsOnlyKeys(1L)
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus::class, names = ["RESERVED", "CLAIMED"])
    fun 같은_요청_키의_진행_중_예약은_그대로_돌려주고_차감하지_않는다(inProgress: ReservationStatus) {
        val existing = InventoryReservation.create(1L, 2, 600L, KEY).apply { status = inProgress }
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(existing))

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to existing.reservationId))
        verify(bucketStockService, never()).reserve(any(), any(), any())
        verify(keyedReservationInserter, never()).insert(any())
        verify(inventoryReservationRepository, never()).releaseRequestKey(any(), any(), any())
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus::class, names = ["CANCELLED", "EXPIRED"])
    fun 같은_요청_키의_예약이_취소됐거나_만료됐으면_키를_풀고_새로_예약한다(closed: ReservationStatus) {
        val old = InventoryReservation.create(1L, 2, 600L, KEY).apply { status = closed }
        ReflectionTestUtils.setField(old, "id", 7L)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(old))

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        assertThat(result.getValue(1L)).isNotEqualTo(old.reservationId)
        verify(inventoryReservationRepository).releaseRequestKey(eq(listOf(7L)), eq(KEY), any())
        verify(bucketStockService).reserve(eq(1L), eq(2), any())
        verify(keyedReservationInserter).insert(any())
        inOrder(inventoryReservationRepository, bucketStockService, keyedReservationInserter) {
            verify(inventoryReservationRepository).releaseRequestKey(eq(listOf(7L)), eq(KEY), any())
            verify(bucketStockService).reserve(eq(1L), eq(2), any())
            verify(keyedReservationInserter).insert(any())
        }
    }

    @Test
    fun 교착으로_다시_할_때_요청_키와_몇_번째_시도였는지_INFO_로그로_남기고_재시도로_센다() {
        val winner = InventoryReservation.create(1L, 1, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), listOf(winner))
        whenever(keyedReservationInserter.insert(any())).thenThrow(deadlock())

        val result = service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(logs.list.map { it.level to it.formattedMessage })
            .containsExactly(Level.INFO to "요청 키 예약이 교착으로 롤백되어 다시 함: requestKey=$KEY, attempt=1")
        assertThat(count("inventory.reserve.retried", "deadlock")).isEqualTo(1.0)
    }

    @Test
    fun 교착이_두_번_이어지면_재시도_로그에_시도_번호가_1_2로_남고_재시도를_두_번_센다() {
        val winner = InventoryReservation.create(1L, 1, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), emptyList(), listOf(winner))
        whenever(keyedReservationInserter.insert(any())).thenThrow(deadlock())

        val result = service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(logs.list.map { it.level to it.formattedMessage }).containsExactly(
            Level.INFO to "요청 키 예약이 교착으로 롤백되어 다시 함: requestKey=$KEY, attempt=1",
            Level.INFO to "요청 키 예약이 교착으로 롤백되어 다시 함: requestKey=$KEY, attempt=2"
        )
        assertThat(count("inventory.reserve.retried", "deadlock")).isEqualTo(2.0)
        verify(keyedReservationInserter, times(2)).insert(any())
    }

    @Test
    fun 교착으로_다시_하기_전에_기한이_임박했으면_INV006으로_끝나고_다시_시도하지_않는다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(keyedReservationInserter.insert(any())).thenThrow(deadlock())
        ReserveDeadline.set(System.currentTimeMillis() + 100)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }
            .isInstanceOf(InventoryBudgetExceededException::class.java)
        verify(keyedReservationInserter, times(1)).insert(any())
        assertThat(count("inventory.reserve.retried", "deadlock")).isEqualTo(1.0)
    }

    @Test
    fun 요청_키_충돌_뒤_먼저_커밋된_예약을_돌려줄_때_시도를_롤백한_뒤_따로_조회하고_INFO_로그를_남기며_키_충돌_재생으로만_센다() {
        val winner = InventoryReservation.create(1L, 1, 600L, KEY)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList(), listOf(winner))
        whenever(keyedReservationInserter.insert(any())).thenThrow(duplicateKey("uk_reservation_request_product"))

        val result = service.batchReserveStock(listOf(1L to 1), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to winner.reservationId))
        assertThat(logs.list.map { it.level to it.formattedMessage })
            .containsExactly(Level.INFO to "요청 키 충돌 뒤 먼저 커밋된 예약을 돌려줌: requestKey=$KEY, count=1")
        verify(transactionManager, times(2)).getTransaction(any())
        verify(transactionManager).rollback(any())
        verify(transactionManager).commit(any())
        inOrder(transactionManager, inventoryReservationRepository, keyedReservationInserter) {
            verify(transactionManager).getTransaction(any())
            verify(inventoryReservationRepository).findByRequestKey(KEY)
            verify(keyedReservationInserter).insert(any())
            verify(transactionManager).rollback(any())
            verify(transactionManager).getTransaction(any())
            verify(inventoryReservationRepository).findByRequestKey(KEY)
            verify(transactionManager).commit(any())
        }
        assertThat(count("inventory.reserve.replayed", "key_conflict")).isEqualTo(1.0)
        assertThat(count("inventory.reserve.replayed", "busy")).isZero()
    }

    @Test
    fun 요청_키_충돌이_재생으로_끝나지_않으면_ERROR_로그에_무엇이_끝나지_않았는지와_원인을_적는다() {
        val failure = duplicateKey("uk_reservation_request_product")
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        whenever(keyedReservationInserter.insert(any())).thenThrow(failure)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1), KEY) }.isSameAs(failure)
        assertThat(logs.list.map { it.level to it.formattedMessage }).containsExactly(
            Level.ERROR to "요청 키 충돌이 재생으로 끝나지 않음: Duplicate entry 'x' for key 'inventory_reservations.uk_reservation_request_product'"
        )
        assertThat(count("inventory.reserve.replayed", "key_conflict")).isZero()
    }

    @Test
    fun 허가를_못_얻어_같은_키의_진행_중_예약을_돌려줄_때_먼저_기다린_뒤_따로_조회하고_INFO_로그를_남기며_허가_초과_재생으로만_센다() {
        val inFlight = InventoryReservation.create(1L, 2, 600L, KEY)
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(InventoryBusyException())
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(inFlight))

        val result = service.batchReserveStock(listOf(1L to 2), KEY)

        assertThat(result).containsExactlyEntriesOf(mapOf(1L to inFlight.reservationId))
        assertThat(logs.list.map { it.level to it.formattedMessage })
            .containsExactly(Level.INFO to "허가 초과 뒤 같은 요청 키의 진행 중 예약을 돌려줌: requestKey=$KEY, count=1")
        inOrder(reservationGate, inventoryReservationRepository) {
            verify(reservationGate).awaitInFlight(KEY, 2_000L)
            verify(inventoryReservationRepository).findByRequestKey(KEY)
        }
        verify(transactionManager).getTransaction(any())
        verify(transactionManager).commit(any())
        assertThat(count("inventory.reserve.replayed", "busy")).isEqualTo(1.0)
        assertThat(count("inventory.reserve.replayed", "key_conflict")).isZero()
    }

    @Test
    fun 허가를_못_얻었고_재고가_모자라면_기다린_뒤_트랜잭션_하나에서_재고를_요청_키보다_먼저_읽고_재고_부족으로_답하며_한_번_센다() {
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(InventoryBusyException())
        whenever(bucketStockService.isSoldOut(listOf(1L to 2))).thenReturn(true)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }
            .isInstanceOf(InventoryInsufficientStockException::class.java)

        inOrder(reservationGate, transactionManager, bucketStockService, inventoryReservationRepository) {
            verify(reservationGate).awaitInFlight(KEY, 2_000L)
            verify(transactionManager).getTransaction(any())
            verify(bucketStockService).isSoldOut(listOf(1L to 2))
            verify(inventoryReservationRepository).findByRequestKey(KEY)
            verify(transactionManager).commit(any())
        }
        verify(transactionManager, times(1)).getTransaction(any())
        assertThat(count("inventory.reserve.sold_out", "busy")).isEqualTo(1.0)
        assertThat(count("inventory.reserve.replayed", "busy")).isZero()
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus::class, names = ["CONFIRMED", "CANCELLED", "EXPIRED"])
    fun 허가를_못_얻었고_같은_요청_키의_예약이_닫힌_것뿐이고_재고가_모자라면_재고_부족으로_답한다(closed: ReservationStatus) {
        val old = InventoryReservation.create(1L, 2, 600L, KEY).apply { status = closed }
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(InventoryBusyException())
        whenever(bucketStockService.isSoldOut(listOf(1L to 2))).thenReturn(true)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(old))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }
            .isInstanceOf(InventoryInsufficientStockException::class.java)
    }

    @Test
    fun 허가를_못_얻었고_재고가_모자라도_같은_요청_키의_예약에_진행_중인_것이_섞여_있으면_429를_그대로_던진다() {
        val busy = InventoryBusyException()
        val reserved = InventoryReservation.create(1L, 1, 600L, KEY)
        val cancelled = InventoryReservation.create(2L, 1, 600L, KEY).apply { status = ReservationStatus.CANCELLED }
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(busy)
        whenever(bucketStockService.isSoldOut(any())).thenReturn(true)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(listOf(reserved, cancelled))

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 1, 2L to 1), KEY) }.isSameAs(busy)
        assertThat(count("inventory.reserve.sold_out", "busy")).isZero()
    }

    @Test
    fun 허가를_얻은_예약은_재고_합을_따로_읽지_않는다() {
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())

        service.batchReserveStock(listOf(1L to 2), KEY)

        verify(bucketStockService, never()).isSoldOut(any())
    }

    @Test
    fun 기한이_멀면_같은_키를_기다리는_시간은_기본_한도_2초를_넘지_않는다() {
        val busy = InventoryBusyException()
        whenever(reservationGate.withPermits<Any>(any(), eq(KEY), any())).thenThrow(busy)
        whenever(inventoryReservationRepository.findByRequestKey(KEY)).thenReturn(emptyList())
        ReserveDeadline.set(System.currentTimeMillis() + 60_000)

        assertThatThrownBy { service.batchReserveStock(listOf(1L to 2), KEY) }.isSameAs(busy)
        verify(reservationGate).awaitInFlight(KEY, 2_000L)
    }

    @Test
    fun 요청_키_예약의_지표_넷은_이름마다_reason_태그_하나만_달고_등록된다() {
        assertThat(meterRegistry.find("inventory.reserve.replayed").counters().map { it.id.tags })
            .containsExactlyInAnyOrder(listOf(Tag.of("reason", "key_conflict")), listOf(Tag.of("reason", "busy")))
        assertThat(meterRegistry.find("inventory.reserve.sold_out").counters().map { it.id.tags })
            .containsExactly(listOf(Tag.of("reason", "busy")))
        assertThat(meterRegistry.find("inventory.reserve.retried").counters().map { it.id.tags })
            .containsExactly(listOf(Tag.of("reason", "deadlock")))
    }

    private fun errorMessages() = logs.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

    private fun keyConflictReplayCount() = count("inventory.reserve.replayed", "key_conflict")

    private fun count(name: String, reason: String) =
        meterRegistry.find(name).counters().single { it.id.tags == listOf(Tag.of("reason", reason)) }.count()

    private fun deadlock() =
        CannotAcquireLockException("insert", SQLException("Deadlock found when trying to get lock", "40001", 1213))

    private fun duplicateKey(constraint: String) =
        DuplicateKeyException("insert", SQLException("Duplicate entry 'x' for key 'inventory_reservations.$constraint'", "23000", 1062))

    companion object {
        private const val KEY = "order-attempt-1"
    }
}
