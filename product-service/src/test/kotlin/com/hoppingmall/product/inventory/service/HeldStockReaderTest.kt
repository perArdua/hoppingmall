package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.HeldQuantity
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.service.HeldStockReader.ShortStock
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.dao.QueryTimeoutException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DisplayName("결제를 기다리는 재고 읽기")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class HeldStockReaderTest {

    private val bucketStockService: BucketStockService = mock()
    private val reservations: InventoryReservationRepository = mock()
    private val transactionManager = mock<PlatformTransactionManager> { on { getTransaction(any()) } doReturn SimpleTransactionStatus() }
    private val now = LocalDateTime.now()

    @Test
    fun 결제를_기다리는_수량이_없으면_돌아올_수_없고_시각도_없다() {
        stock(A to 0)

        assertThat(reader().shortOf(listOf(A to 1))).containsExactly(ShortStock(A, 0, false, null))
    }

    @Test
    fun 기다리는_수량을_더해_살_수_있으면_돌아올_수_있고_가장_늦은_예약이_풀리는_시각을_알린다() {
        stock(A to 1)
        held(HeldQuantity(A, 2, now.minusMinutes(1)))

        assertThat(reader().shortOf(listOf(A to 3)))
            .containsExactly(ShortStock(A, 2, true, now.minusMinutes(1).plusSeconds(1_040)))
    }

    @Test
    fun 기다리는_수량이_모두_돌아와도_모자라면_돌아올_수_있다고_하지_않는다() {
        stock(A to 1)
        held(HeldQuantity(A, 2, now))

        assertThat(reader().shortOf(listOf(A to 4)).single().mayReturn).isFalse()
    }

    @ParameterizedTest
    @CsvSource("1,1040", "100,1040", "101,1110", "300,1180")
    fun 다른_상품까지_풀어야_할_예약이_한_번에_풀_수_있는_수를_넘으면_그만큼_늦게_풀린다고_알린다(heldEverywhere: Long, seconds: Long) {
        stock(A to 0)
        held(HeldQuantity(A, 1, now))
        whenever(reservations.countHeldUpTo(any())).thenReturn(heldEverywhere)

        assertThat(reader().shortOf(listOf(A to 1)).single().heldUntil).isEqualTo(now.plusSeconds(seconds))
    }

    @ParameterizedTest
    @CsvSource("300,1180", "301,")
    fun 센_예약이_상한까지면_시각을_알리고_상한을_넘으면_돌아올_수_있다고만_한다(heldEverywhere: Long, seconds: Long?) {
        stock(A to 0)
        held(HeldQuantity(A, 1, now))
        whenever(reservations.countHeldUpTo(301)).thenReturn(heldEverywhere)

        assertThat(reader(maxCounted = 300).shortOf(listOf(A to 1)))
            .containsExactly(ShortStock(A, 1, true, seconds?.let { now.plusSeconds(it) }))
    }

    @Test
    fun 모자란_상품이_없거나_모자란_상품을_기다리는_예약이_없으면_전체_예약을_세지_않는다() {
        stock(A to 1, B to 0)
        held(HeldQuantity(A, 1, now))
        val reader = reader()

        assertThat(reader.shortOf(listOf(A to 1, B to 1))).containsExactly(ShortStock(B, 0, false, null))

        verify(reservations, never()).countHeldUpTo(any())
    }

    @Test
    fun 재고가_있던_상품은_기억하지_않아_나중에_모자라면_시각까지_새로_읽는다() {
        stock(A to 1)
        held(HeldQuantity(A, 1, now))
        val reader = reader(maxStalenessMs = 60_000)
        assertThat(reader.shortOf(listOf(A to 1))).isEmpty()

        assertThat(reader.shortOf(listOf(A to 2))).containsExactly(ShortStock(A, 1, true, now.plusSeconds(1_040)))
    }

    @Test
    fun 풀렸어야_할_시각이_지났으면_지키지_못할_시각을_알리지_않되_돌아올_수_있다고는_한다() {
        stock(A to 0)
        held(HeldQuantity(A, 1, now.minusMinutes(18)))

        assertThat(reader().shortOf(listOf(A to 1))).containsExactly(ShortStock(A, 1, true, null))
    }

    @Test
    fun 그사이_재고가_돌아왔거나_재고를_모르는_상품은_알리지_않고_모자란_상품만_알린다() {
        stock(A to 3, C to 0)

        assertThat(reader().shortOf(listOf(A to 3, B to 1, C to 1)).map { it.productId }).containsExactly(C)
    }

    @Test
    fun 상품마다_주문한_수량으로_모자란지_가려_수량이_적은_상품과_함께_주문해도_모자란_상품을_알린다() {
        stock(A to 3, B to 1)
        held(HeldQuantity(A, 2, now))

        assertThat(reader().shortOf(listOf(A to 5, B to 1))).containsExactly(ShortStock(A, 2, true, now.plusSeconds(1_040)))
    }

    @Test
    fun 돌아올_수_있다는_답은_잠시_다시_쓰고_시간이_지나면_새로_읽는다() {
        stock(A to 0)
        held(HeldQuantity(A, 1, now))
        val reader = reader(maxStalenessMs = 300)

        repeat(3) { assertThat(reader.shortOf(listOf(A to 1)).single().mayReturn).isTrue() }
        verify(reservations, times(1)).sumHeldByProduct(any())

        held()
        await().atMost(Duration.ofSeconds(5)).until { !reader.shortOf(listOf(A to 1)).single().mayReturn }
    }

    @Test
    fun 돌아올_수_없다는_답은_기억하지_않고_매번_새로_읽는다() {
        stock(A to 0)
        val reader = reader(maxStalenessMs = 60_000)
        assertThat(reader.shortOf(listOf(A to 1)).single().mayReturn).isFalse()

        held(HeldQuantity(A, 1, now))

        assertThat(reader.shortOf(listOf(A to 1)).single().mayReturn).isTrue()
    }

    @Test
    fun 기억한_수량으로_모자란_주문은_새로_읽어_그사이_늘어난_재고를_놓치지_않는다() {
        stock(A to 0)
        held(HeldQuantity(A, 1, now))
        val reader = reader(maxStalenessMs = 60_000)
        assertThat(reader.shortOf(listOf(A to 1)).single().mayReturn).isTrue()

        stock(A to 4)

        assertThat(reader.shortOf(listOf(A to 5)).single().mayReturn).isTrue()
    }

    @Test
    fun 기억하는_상품과_처음_보는_상품을_함께_주문하면_둘_다_알린다() {
        stock(A to 0)
        held(HeldQuantity(A, 1, now))
        val reader = reader(maxStalenessMs = 60_000)
        reader.shortOf(listOf(A to 1))
        stock(B to 0)

        assertThat(reader.shortOf(listOf(A to 1, B to 1)).map { it.productId to it.mayReturn })
            .containsExactly(A to true, B to false)
    }

    @Test
    fun 재고와_예약을_시간_제한이_있는_읽기_전용_스냅샷_하나에서_읽는다() {
        stock(A to 0)
        held(HeldQuantity(A, 1, now))

        reader().shortOf(listOf(A to 1))

        inOrder(transactionManager, bucketStockService, reservations) {
            verify(transactionManager).getTransaction(argThat {
                isReadOnly && isolationLevel == TransactionDefinition.ISOLATION_REPEATABLE_READ && timeout == 1
            })
            verify(bucketStockService).committedStocks(any())
            verify(reservations).sumHeldByProduct(any())
            verify(reservations).countHeldUpTo(any())
            verify(transactionManager).commit(any())
        }
        verify(transactionManager, times(1)).getTransaction(any())
    }

    @Test
    fun 읽기가_밀리면_정한_수만_기다리고_그보다_많은_품절_답은_기다리지_않는다() {
        val release = CountDownLatch(1)
        whenever(bucketStockService.committedStocks(any())).thenAnswer {
            release.await(20, TimeUnit.SECONDS)
            mapOf(A to 0L)
        }
        val reader = HeldStockReader(bucketStockService, reservations, transactionManager, maxWaitMs = 20_000, maxReads = 1)
        val callers = Executors.newFixedThreadPool(5)
        val asked = List(5) { callers.submit(Callable { reader.shortOf(listOf(A to 1)) }) }

        await().atMost(Duration.ofSeconds(10)).until { asked.count { it.isDone } == 1 }
        assertThat(asked.single { it.isDone }.get()).isEmpty()

        release.countDown()
        assertThat(asked.map { it.get(10, TimeUnit.SECONDS).size }.sorted()).containsExactly(0, 1, 1, 1, 1)
        callers.shutdownNow()
    }

    @Test
    fun 읽지_못하면_돌아올_수_없다고_하지_않고_아무것도_알리지_않는다() {
        whenever(bucketStockService.committedStocks(any())).thenThrow(QueryTimeoutException("늦음"))

        assertThat(reader().shortOf(listOf(A to 1))).isEmpty()
    }

    @Test
    fun 읽기가_늦어지면_정한_시간만_기다리고_아무것도_알리지_않는다() {
        val release = CountDownLatch(1)
        whenever(bucketStockService.committedStocks(any())).thenAnswer {
            release.await(10, TimeUnit.SECONDS)
            mapOf(A to 0L)
        }
        val started = System.nanoTime()

        val short = reader().shortOf(listOf(A to 1))

        assertThat(short).isEmpty()
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5))
        release.countDown()
    }

    @ParameterizedTest
    @CsvSource(
        "0,70,100,1000,500,4,1,payment-wait", "900,0,100,1000,500,4,1,release-interval", "900,70,0,1000,500,4,1,release-batch",
        "900,70,100,0,500,4,1,max-staleness", "900,70,100,1000,0,4,1,max-wait", "900,70,100,1000,500,0,1,max-reads",
        "900,70,100,1000,500,4,0,max-counted"
    )
    fun 설정값이_1보다_작으면_생성할_수_없다(
        wait: Long, interval: Long, batch: Long, staleness: Long, maxWait: Long, maxReads: Int, maxCounted: Long, key: String
    ) {
        assertThatThrownBy {
            HeldStockReader(bucketStockService, reservations, transactionManager, wait, interval, batch, staleness, maxWait, maxReads, maxCounted)
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("inventory.held.$key")
    }

    private fun reader(maxStalenessMs: Long = 1_000, maxCounted: Long = 10_000) =
        HeldStockReader(bucketStockService, reservations, transactionManager, maxStalenessMs = maxStalenessMs, maxCounted = maxCounted)

    private fun stock(vararg stocks: Pair<Long, Int>) {
        whenever(bucketStockService.committedStocks(any())).thenReturn(stocks.associate { (productId, stock) -> productId to stock.toLong() })
    }

    private fun held(vararg quantities: HeldQuantity) {
        whenever(reservations.sumHeldByProduct(argThat { contains(A) })).thenReturn(quantities.toList())
        whenever(reservations.countHeldUpTo(any())).thenReturn(1)
    }

    private companion object {
        const val A = 1L
        const val B = 2L
        const val C = 3L
    }
}
