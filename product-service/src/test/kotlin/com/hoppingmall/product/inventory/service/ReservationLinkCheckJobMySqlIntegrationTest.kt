package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.exception.ReservationConfirmFailedException
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.hoppingmall.product.support.cancelReservation
import com.hoppingmall.product.support.reserveStock
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Limit
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@DisplayName("예약 링크 확인 잡 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=bucket", "inventory.bucket.count=8", "inventory.semaphore.permits=64"])
class ReservationLinkCheckJobMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var commandService: InventoryCommandService

    @Autowired
    private lateinit var reservationRepository: InventoryReservationRepository

    @Autowired
    private lateinit var bucketStockService: BucketStockService

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val port = FakeLinkPort()

    @Test
    fun 만료_시각이_지난_예약_중_연결된_것은_CLAIMED로_24시간_미뤄지고_연결_안_된_것은_EXPIRED로_한_번만_복원된다() {
        seed(PRODUCT_ID)
        val linked = reserve(PRODUCT_ID, 3)
        val unlinked = reserve(PRODUCT_ID, 2)
        makeExpired(linked, unlinked)
        port.linked = setOf(linked)
        val now = LocalDateTime.now()

        val first = job().runCycle(now)
        val second = job().runCycle(LocalDateTime.now())

        assertThat(first.linked).isEqualTo(1)
        assertThat(first.aborted).isEqualTo(1)
        assertThat(first.failed).isFalse()
        assertThat(second.linked + second.aborted + second.floor).isZero()
        assertThat(status(linked)).isEqualTo("CLAIMED")
        assertThat(Duration.between(now, expiresAt(linked))).isBetween(Duration.ofHours(24).minusMinutes(1), Duration.ofHours(24).plusMinutes(1))
        assertThat(status(unlinked)).isEqualTo("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 만료_시각이_지나지_않은_예약은_묻지_않는다() {
        seed(PRODUCT_ID)
        val alive = reserve(PRODUCT_ID, 3)
        val expired = reserve(PRODUCT_ID, 2)
        makeExpired(expired)

        job().runCycle(LocalDateTime.now())

        assertThat(port.askedIds()).containsExactly(expired)
        assertThat(status(alive)).isEqualTo("RESERVED")
        assertThat(status(expired)).isEqualTo("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
    }

    @Test
    fun 만료_시각이_지난_CONFIRMED와_CANCELLED_예약은_묻지_않고_그대로_둔다() {
        seed(PRODUCT_ID)
        val confirmed = reserve(PRODUCT_ID, 6)
        val cancelled = reserve(PRODUCT_ID, 7)
        val expired = reserve(PRODUCT_ID, 3)
        assertThat(commandService.confirmReservations(listOf(confirmed))).isTrue()
        commandService.cancelReservation(cancelled)
        makeExpired(confirmed, cancelled, expired)
        makeCreatedBefore(confirmed, LAST_RESORT_SECONDS + 1)
        makeCreatedBefore(cancelled, LAST_RESORT_SECONDS + 1)

        val result = job().runCycle(LocalDateTime.now())

        assertThat(port.askedIds()).containsExactly(expired)
        assertThat(result.aborted).isEqualTo(1)
        assertThat(result.floor).isZero()
        assertThat(status(confirmed)).isEqualTo("CONFIRMED")
        assertThat(status(cancelled)).isEqualTo("CANCELLED")
        assertThat(status(expired)).isEqualTo("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(74)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 만료_시각과_바닥_시간이_지난_EXPIRED_예약은_묻지도_다시_복원하지도_않는다() {
        seed(PRODUCT_ID)
        val alreadyExpired = reserve(PRODUCT_ID, 3)
        jdbcTemplate.update("UPDATE inventory_reservations SET status = 'EXPIRED' WHERE reservation_id = ?", alreadyExpired)
        jdbcTemplate.update(
            "UPDATE inventory_buckets SET stock_quantity = stock_quantity + 3 WHERE product_id = ? AND bucket_no = 0", PRODUCT_ID
        )
        makeExpired(alreadyExpired)
        makeCreatedBefore(alreadyExpired, LAST_RESORT_SECONDS + 1)

        val result = job().runCycle(LocalDateTime.now())

        assertThat(port.asked).isEmpty()
        assertThat(result.batches).isZero()
        assertThat(result.linked + result.aborted + result.floor).isZero()
        assertThat(status(alreadyExpired)).isEqualTo("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 만료_시각이_지난_예약이_없으면_포트를_부르지_않는다() {
        seed(PRODUCT_ID)
        val alive = reserve(PRODUCT_ID, 3)

        val result = job().runCycle(LocalDateTime.now())

        assertThat(port.asked).isEmpty()
        assertThat(result.batches).isZero()
        assertThat(status(alive)).isEqualTo("RESERVED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
    }

    @Test
    fun 포트가_예외를_던지면_그_주기에는_아무것도_바뀌지_않는다() {
        seed(PRODUCT_ID)
        val expired = reserve(PRODUCT_ID, 2)
        makeExpired(expired)
        port.failure = IllegalStateException("연결 조회 실패")

        val result = job().runCycle(LocalDateTime.now())

        assertThat(result.failed).isTrue()
        assertThat(result.linked + result.aborted + result.floor).isZero()
        assertThat(port.askedIds()).containsExactly(expired)
        assertThat(status(expired)).isEqualTo("RESERVED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(78)
    }

    @Test
    fun 연결_확인이_600초_넘게_실패해도_예약을_그대로_두고_다시_답하는_첫_주기에_연결된_예약을_CLAIMED로_바꿔_확정된다() {
        seed(PRODUCT_ID)
        val linked = reserve(PRODUCT_ID, 3)
        val unlinked = reserve(PRODUCT_ID, 2)
        makeExpired(linked, unlinked)
        makeCreatedBefore(linked, OLD_FLOOR_SECONDS + 1)
        makeCreatedBefore(unlinked, OLD_FLOOR_SECONDS + 1)
        port.linked = setOf(linked)
        port.failure = IllegalStateException("연결 조회 실패")
        val job = job()

        val failing = (1..3).map { job.runCycle(LocalDateTime.now()) }

        assertThat(failing.map { it.failed }).containsOnly(true)
        assertThat(failing.sumOf { it.floor }).isZero()
        assertThat(listOf(status(linked), status(unlinked))).containsOnly("RESERVED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(75)

        port.failure = null
        val recovered = job.runCycle(LocalDateTime.now())

        assertThat(recovered.linked).isEqualTo(1)
        assertThat(recovered.aborted).isEqualTo(1)
        assertThat(recovered.floor).isZero()
        assertThat(status(linked)).isEqualTo("CLAIMED")
        assertThat(status(unlinked)).isEqualTo("EXPIRED")
        assertThat(commandService.confirmReservations(listOf(linked))).isTrue()
        assertThat(status(linked)).isEqualTo("CONFIRMED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 연결되지_않았다는_답을_받은_예약은_나이와_관계없이_만료되고_재고는_한_번만_돌아온다() {
        seed(PRODUCT_ID)
        val reservations = (1..3).map { reserve(PRODUCT_ID, it) }
        makeExpired(*reservations.toTypedArray())
        makeCreatedBefore(reservations[1], OLD_FLOOR_SECONDS + 1)
        makeCreatedBefore(reservations[2], LAST_RESORT_SECONDS + 60)

        val first = job().runCycle(LocalDateTime.now())
        val second = job().runCycle(LocalDateTime.now())

        assertThat(port.askedIds()).containsExactlyInAnyOrderElementsOf(reservations)
        assertThat(first.aborted).isEqualTo(3)
        assertThat(first.floor + second.aborted + second.floor).isZero()
        assertThat(reservations.map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 만든_지_24시간이_지나도록_답을_받지_못한_예약은_물어본_뒤에_만료되고_재고가_한_번만_돌아온다() {
        seed(PRODUCT_ID)
        val unanswered = reserve(PRODUCT_ID, 3)
        val recent = reserve(PRODUCT_ID, 2)
        makeExpired(unanswered, recent)
        makeCreatedBefore(unanswered, LAST_RESORT_SECONDS + 60)
        makeCreatedBefore(recent, LAST_RESORT_SECONDS - 60)
        port.failure = IllegalStateException("연결 조회 실패")
        val job = job()

        val first = job.runCycle(LocalDateTime.now())
        val second = job.runCycle(LocalDateTime.now())

        assertThat(port.asked.first()).containsExactlyInAnyOrder(unanswered, recent)
        assertThat(first.failed).isTrue()
        assertThat(first.floor).isEqualTo(1)
        assertThat(second.floor).isZero()
        assertThat(status(unanswered)).isEqualTo("EXPIRED")
        assertThat(status(recent)).isEqualTo("RESERVED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(78)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 만든_지_24시간이_지난_예약도_연결됐다는_답을_받으면_풀지_않고_CLAIMED로_바꾼다() {
        seed(PRODUCT_ID)
        val linked = reserve(PRODUCT_ID, 3)
        makeExpired(linked)
        makeCreatedBefore(linked, LAST_RESORT_SECONDS + 60)
        port.linked = setOf(linked)

        val first = job().runCycle(LocalDateTime.now())
        val second = job().runCycle(LocalDateTime.now())

        assertThat(first.linked).isEqualTo(1)
        assertThat(first.floor + second.floor).isZero()
        assertThat(status(linked)).isEqualTo("CLAIMED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 예약_하나가_물을_때마다_실패하게_해도_나머지_예약은_몇_주기_안에_모두_처리된다() {
        seed(PRODUCT_ID)
        seed(OTHER_PRODUCT_ID)
        val reservations = (1..8).map { reserve(PRODUCT_ID, 1) } + (1..4).map { reserve(OTHER_PRODUCT_ID, 1) }
        makeExpired(*reservations.toTypedArray())
        val failing = reservations[2]
        val linked = reservations.filterIndexed { index, _ -> index % 2 == 1 }.toSet()
        port.linked = linked
        port.failsWith = failing
        val job = job(batchSize = 4)

        repeat(12) {
            makeExpired(reserve(OTHER_PRODUCT_ID, 1))
            job.runCycle(LocalDateTime.now())
        }

        assertThat(status(failing)).isEqualTo("RESERVED")
        assertThat(linked.map { status(it) }).containsOnly("CLAIMED")
        assertThat((reservations - linked - failing).map { status(it) }).containsOnly("EXPIRED")
        assertConserved(PRODUCT_ID)
        assertConserved(OTHER_PRODUCT_ID)
    }

    @Test
    fun 바닥_시간이_지난_예약을_잡_두_개가_동시에_물어도_연결된_예약은_풀리지_않고_나머지는_한_번만_복원된다() {
        seed(PRODUCT_ID)
        val reservations = (1..10).map { reserve(PRODUCT_ID, 1) }
        makeExpired(*reservations.toTypedArray())
        reservations.forEach { makeCreatedBefore(it, LAST_RESORT_SECONDS + 60) }
        val linked = reservations.filterIndexed { index, _ -> index % 2 == 0 }.toSet()
        port.linked = linked
        val deadlocksBefore = deadlocks()
        val start = CountDownLatch(1)
        val now = LocalDateTime.now()

        val futures = (1..2).map {
            val job = job()
            executor.submit<ReservationLinkCheckJob.CycleResult> { start.await(); job.runCycle(now) }
        }
        start.countDown()
        val results = futures.map { it.get(60, TimeUnit.SECONDS) }

        assertThat(results.sumOf { it.linked }).isEqualTo(5)
        assertThat(results.sumOf { it.aborted + it.floor }).isEqualTo(5)
        assertThat(linked.map { status(it) }).containsOnly("CLAIMED")
        assertThat((reservations - linked).map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(75)
        assertConserved(PRODUCT_ID)
        assertThat(deadlocks() - deadlocksBefore).isZero()
    }

    @Test
    fun 만료_시각이_지났지만_아직_묻지_않은_예약은_확정이_거듭_오거나_동시에_와도_모두_true이고_재고는_한_번만_빠진다() {
        seed(PRODUCT_ID)
        val reservationId = reserve(PRODUCT_ID, 3)
        makeExpired(reservationId)
        makeCreatedBefore(reservationId, OLD_FLOOR_SECONDS + 1)
        val start = CountDownLatch(1)

        val futures = (1..8).map {
            executor.submit<Boolean> { start.await(); commandService.confirmReservations(listOf(reservationId)) }
        }
        start.countDown()

        assertThat(futures.map { it.get(60, TimeUnit.SECONDS) }).containsOnly(true)
        assertThat((1..3).map { commandService.confirmReservations(listOf(reservationId)) }).containsOnly(true)
        assertThat(job().runCycle(LocalDateTime.now()).batches).isZero()
        assertThat(status(reservationId)).isEqualTo("CONFIRMED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 잡이_만료시키려는_예약을_취소가_먼저_잡고_있으면_복원은_한_번만_일어난다() {
        seed(PRODUCT_ID)
        val reservationId = reserve(PRODUCT_ID, 3)
        makeExpired(reservationId)
        val job = job()

        val result = runWhileHolding(
            { connection ->
                connection.prepareStatement(
                    "UPDATE inventory_reservations SET status = 'CANCELLED' WHERE reservation_id = ? AND status = 'RESERVED'"
                ).use { it.setString(1, reservationId); assertThat(it.executeUpdate()).isEqualTo(1) }
                connection.prepareStatement(
                    "UPDATE inventory_buckets SET stock_quantity = stock_quantity + 3 WHERE product_id = ? AND bucket_no = 0"
                ).use { it.setLong(1, PRODUCT_ID); assertThat(it.executeUpdate()).isEqualTo(1) }
            },
            "링크 확인 잡",
            "inventory_reservations"
        ) {
            job.runCycle(LocalDateTime.now())
        }

        assertThat(result.isSuccess).isTrue()
        assertThat(port.askedIds()).containsExactly(reservationId)
        assertThat(status(reservationId)).isEqualTo("CANCELLED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 한_묶음의_예약_하나를_취소가_먼저_잡고_있으면_나머지_예약만_만료되고_취소된_수량은_다시_복원하지_않는다() {
        seed(PRODUCT_ID)
        val first = reserve(PRODUCT_ID, 2)
        val cancelling = reserve(PRODUCT_ID, 3)
        val last = reserve(PRODUCT_ID, 4)
        makeExpired(first, cancelling, last)
        val job = job()
        val cycle = AtomicReference<ReservationLinkCheckJob.CycleResult>()

        val result = runWhileHolding(
            { connection ->
                connection.prepareStatement(
                    "UPDATE inventory_reservations SET status = 'CANCELLED' WHERE reservation_id = ? AND status = 'RESERVED'"
                ).use { it.setString(1, cancelling); assertThat(it.executeUpdate()).isEqualTo(1) }
                connection.prepareStatement(
                    "UPDATE inventory_buckets SET stock_quantity = stock_quantity + 3 WHERE product_id = ? AND bucket_no = 0"
                ).use { it.setLong(1, PRODUCT_ID); assertThat(it.executeUpdate()).isEqualTo(1) }
            },
            "링크 확인 잡",
            "inventory_reservations"
        ) {
            cycle.set(job.runCycle(LocalDateTime.now()))
        }

        assertThat(result.isSuccess).isTrue()
        assertThat(cycle.get().aborted).isEqualTo(2)
        assertThat(cycle.get().floor).isZero()
        assertThat(port.askedIds()).containsExactlyInAnyOrder(first, cancelling, last)
        assertThat(status(first)).isEqualTo("EXPIRED")
        assertThat(status(cancelling)).isEqualTo("CANCELLED")
        assertThat(status(last)).isEqualTo("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 잡이_만료시키려는_예약을_확정이_먼저_잡고_있으면_확정만_반영되고_복원하지_않는다() {
        seed(PRODUCT_ID)
        val reservationId = reserve(PRODUCT_ID, 3)
        makeExpired(reservationId)
        val job = job()

        val result = runWhileHolding(
            { connection ->
                connection.prepareStatement(
                    "UPDATE inventory_reservations SET status = 'CONFIRMED' WHERE reservation_id = ? AND status = 'RESERVED'"
                ).use { it.setString(1, reservationId); assertThat(it.executeUpdate()).isEqualTo(1) }
            },
            "링크 확인 잡",
            "inventory_reservations"
        ) {
            job.runCycle(LocalDateTime.now())
        }

        assertThat(result.isSuccess).isTrue()
        assertThat(status(reservationId)).isEqualTo("CONFIRMED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(77)
    }

    @Test
    fun 잡이_먼저_만료시킨_예약은_확정이_실패하고_재고는_복원된_채로_남는다() {
        seed(PRODUCT_ID)
        val reservationId = reserve(PRODUCT_ID, 3)
        makeExpired(reservationId)

        job().runCycle(LocalDateTime.now())

        assertThatThrownBy { commandService.confirmReservations(listOf(reservationId)) }
            .isInstanceOf(ReservationConfirmFailedException::class.java)
        assertThat(status(reservationId)).isEqualTo("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
    }

    @Test
    fun 잡_두_개가_같은_대상을_동시에_돌아도_예약마다_한_번만_처리된다() {
        seed(PRODUCT_ID)
        seed(OTHER_PRODUCT_ID)
        val reservations = (1..10).flatMap { listOf(reserve(PRODUCT_ID, 1), reserve(OTHER_PRODUCT_ID, 2)) }
        makeExpired(*reservations.toTypedArray())
        val linked = reservations.filterIndexed { index, _ -> index % 4 < 2 }.toSet()
        port.linked = linked
        val deadlocksBefore = deadlocks()
        val start = CountDownLatch(1)
        val now = LocalDateTime.now()

        val futures = (1..2).map {
            val job = job()
            executor.submit<ReservationLinkCheckJob.CycleResult> { start.await(); job.runCycle(now) }
        }
        start.countDown()
        val results = futures.map { it.get(60, TimeUnit.SECONDS) }

        assertThat(results.sumOf { it.linked }).isEqualTo(10)
        assertThat(results.sumOf { it.aborted }).isEqualTo(10)
        assertThat(reservations.filter { it in linked }.map { status(it) }).containsOnly("CLAIMED")
        assertThat(reservations.filterNot { it in linked }.map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(75)
        assertThat(bucketSum(OTHER_PRODUCT_ID)).isEqualTo(70)
        assertConserved(PRODUCT_ID)
        assertConserved(OTHER_PRODUCT_ID)
        assertThat(deadlocks() - deadlocksBefore).isZero()
    }

    @Test
    fun 남은_예약이_적어_상태_인덱스로_잠그는_계획에서도_잡_두_개가_동시에_돌면_교착하지_않는다() {
        seed(PRODUCT_ID)
        insertFinishedReservations(900)
        val reservations = (1..10).map { reserve(PRODUCT_ID, 1) }
        makeExpired(*reservations.toTypedArray())
        jdbcTemplate.queryForList("ANALYZE TABLE inventory_reservations")
        val linked = reservations.filterIndexed { index, _ -> index % 2 == 0 }.toSet()
        port.linked = linked
        val deadlocksBefore = deadlocks()
        val start = CountDownLatch(1)
        val now = LocalDateTime.now()

        val futures = (1..2).map {
            val job = job()
            executor.submit<ReservationLinkCheckJob.CycleResult> { start.await(); job.runCycle(now) }
        }
        start.countDown()
        val results = futures.map { it.get(60, TimeUnit.SECONDS) }

        assertThat(results.sumOf { it.linked }).isEqualTo(5)
        assertThat(results.sumOf { it.aborted }).isEqualTo(5)
        assertThat(reservations.filter { it in linked }.map { status(it) }).containsOnly("CLAIMED")
        assertThat(reservations.filterNot { it in linked }.map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(75)
        assertConserved(PRODUCT_ID)
        assertThat(deadlocks() - deadlocksBefore).isZero()
    }

    @Test
    fun 대상이_묶음_크기보다_많으면_한_주기_안에서_묶음을_이어_모두_처리한다() {
        seed(PRODUCT_ID)
        val reservations = (1..8).map { reserve(PRODUCT_ID, 1) }
        makeExpired(*reservations.toTypedArray())

        val result = job(batchSize = 3).runCycle(LocalDateTime.now())

        assertThat(result.batches).isEqualTo(3)
        assertThat(result.aborted).isEqualTo(8)
        assertThat(port.asked.map { it.size }).containsExactly(3, 3, 2)
        assertThat(port.askedIds()).containsExactlyInAnyOrderElementsOf(reservations)
        assertThat(reservations.map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
    }

    @Test
    fun 포트가_실패하는_동안_바닥_시간이_지난_예약은_한_주기에_오래된_것부터_묶음_크기만큼만_만료되고_나머지는_다음_주기에_만료된다() {
        seed(PRODUCT_ID)
        val reservations = (1..5).map { reserve(PRODUCT_ID, 1) }
        makeExpired(*reservations.toTypedArray())
        reservations.forEachIndexed { index, reservationId -> makeCreatedBefore(reservationId, LAST_RESORT_SECONDS + 60 + index * 10) }
        port.failure = IllegalStateException("연결 조회 실패")
        val job = job(batchSize = 3)

        val first = job.runCycle(LocalDateTime.now())

        assertThat(first.floor).isEqualTo(3)
        assertThat(reservations.takeLast(3).map { status(it) }).containsOnly("EXPIRED")
        assertThat(reservations.take(2).map { status(it) }).containsOnly("RESERVED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(78)

        val second = job.runCycle(LocalDateTime.now())

        assertThat(second.floor).isEqualTo(2)
        assertThat(reservations.map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 한_묶음을_묻는_동안_주기_예산을_넘기면_그_주기는_거기서_끝내고_남은_예약은_다음_주기에_처리한다() {
        seed(PRODUCT_ID)
        val reservations = (1..8).map { reserve(PRODUCT_ID, 1) }
        makeExpired(*reservations.toTypedArray())
        port.delayMs = 1200

        val first = job(batchSize = 3, budgetMs = 1000).runCycle(LocalDateTime.now())

        assertThat(first.batches).isEqualTo(1)
        assertThat(first.aborted).isEqualTo(3)
        assertThat(reservations.count { status(it) == "RESERVED" }).isEqualTo(5)
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(75)

        port.delayMs = 0
        val second = job(batchSize = 3).runCycle(LocalDateTime.now())

        assertThat(second.batches).isEqualTo(2)
        assertThat(second.aborted).isEqualTo(5)
        assertThat(reservations.map { status(it) }).containsOnly("EXPIRED")
        assertThat(bucketSum(PRODUCT_ID)).isEqualTo(80)
        assertConserved(PRODUCT_ID)
    }

    @Test
    fun 이어서_찾으면_만료_시각이_같은_예약도_마지막으로_찾은_것_다음부터_빠짐없이_한_번씩_나온다() {
        seed(PRODUCT_ID)
        val expiresLater = reserve(PRODUCT_ID, 1)
        val sameExpiry = (1..4).map { reserve(PRODUCT_ID, 1) }
        makeExpired(expiresLater)
        val sameExpiresAt = LocalDateTime.now().minusMinutes(2)
        sameExpiry.forEach {
            jdbcTemplate.update("UPDATE inventory_reservations SET expires_at = ? WHERE reservation_id = ?", sameExpiresAt, it)
        }
        val now = LocalDateTime.now()

        val first = reservationRepository.findExpiredAfter(PRODUCT_ID, now, now.minusDays(1), 0, Limit.of(2))
        val rest = reservationRepository.findExpiredAfter(PRODUCT_ID, now, first.last().expiresAt, first.last().id, Limit.of(10))

        assertThat(first.map { it.reservationId }).containsExactlyElementsOf(sameExpiry.take(2))
        assertThat(rest.map { it.reservationId }).containsExactlyElementsOf(sameExpiry.drop(2) + expiresLater)
    }

    private fun job(batchSize: Int = 500, budgetMs: Long = 2500) = ReservationLinkCheckJob(
        reservationRepository, bucketStockService, port, transactionManager, SimpleMeterRegistry(),
        batchSize, budgetMs, 24
    )

    private fun seed(productId: Long) {
        (0 until 8).forEach { bucketNo ->
            jdbcTemplate.update(
                "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
                productId, bucketNo, 10
            )
        }
    }

    private fun reserve(productId: Long, quantity: Int): String = commandService.reserveStock(productId, quantity)

    private fun insertFinishedReservations(count: Int) {
        jdbcTemplate.update(
            """
            INSERT INTO inventory_reservations (reservation_id, product_id, quantity, status, expires_at, created_at, updated_at)
            WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < ?)
            SELECT UUID(), ? + (n % 50), 1, IF(n % 2 = 0, 'CONFIRMED', 'EXPIRED'),
                   NOW() - INTERVAL 1 DAY, NOW() - INTERVAL 1 DAY, NOW() - INTERVAL 1 DAY
            FROM seq
            """.trimIndent(),
            count, FINISHED_PRODUCT_ID_BASE
        )
    }

    private fun makeExpired(vararg reservationIds: String) {
        reservationIds.forEach {
            jdbcTemplate.update(
                "UPDATE inventory_reservations SET expires_at = ? WHERE reservation_id = ?",
                LocalDateTime.now().minusMinutes(1), it
            )
        }
    }

    private fun makeCreatedBefore(reservationId: String, seconds: Long) {
        jdbcTemplate.update(
            "UPDATE inventory_reservations SET created_at = ? WHERE reservation_id = ?",
            LocalDateTime.now().minusSeconds(seconds), reservationId
        )
    }

    private fun status(reservationId: String): String =
        jdbcTemplate.queryForObject("SELECT status FROM inventory_reservations WHERE reservation_id = ?", String::class.java, reservationId)!!

    private fun expiresAt(reservationId: String): LocalDateTime =
        jdbcTemplate.queryForObject("SELECT expires_at FROM inventory_reservations WHERE reservation_id = ?", LocalDateTime::class.java, reservationId)!!

    private fun bucketSum(productId: Long): Int =
        jdbcTemplate.queryForObject("SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, productId)!!

    private fun heldQuantity(productId: Long): Int =
        jdbcTemplate.queryForObject(
            "SELECT COALESCE(SUM(quantity), 0) FROM inventory_reservations WHERE product_id = ? AND status IN ('RESERVED', 'CLAIMED', 'CONFIRMED')",
            Int::class.java, productId
        )!!

    private fun assertConserved(productId: Long) {
        val stocks = jdbcTemplate.queryForList(
            "SELECT stock_quantity FROM inventory_buckets WHERE product_id = ? ORDER BY bucket_no", Int::class.java, productId
        )
        assertThat(stocks).allMatch { it >= 0 }
        assertThat(stocks.sum() + heldQuantity(productId)).isEqualTo(INITIAL)
    }

    private fun deadlocks(): Long =
        jdbcTemplate.queryForObject(
            "SELECT `COUNT` FROM information_schema.INNODB_METRICS WHERE NAME = 'lock_deadlocks'",
            Long::class.java
        )!!

    private class FakeLinkPort : ReservationLinkPort {
        val asked = CopyOnWriteArrayList<List<String>>()

        @Volatile
        var linked: Set<String> = emptySet()

        @Volatile
        var failure: RuntimeException? = null

        @Volatile
        var failsWith: String? = null

        @Volatile
        var delayMs: Long = 0

        fun askedIds(): List<String> = asked.flatten()

        override fun check(reservationIds: List<String>): ReservationLinkPort.LinkResult {
            asked.add(reservationIds.toList())
            if (delayMs > 0) Thread.sleep(delayMs)
            failure?.let { throw it }
            check(failsWith !in reservationIds) { "연결 조회 실패" }
            return ReservationLinkPort.LinkResult(
                reservationIds.filter { it in linked },
                reservationIds.filterNot { it in linked }
            )
        }
    }

    companion object {
        private const val PRODUCT_ID = 14_001L
        private const val OTHER_PRODUCT_ID = 14_002L
        private const val FINISHED_PRODUCT_ID_BASE = 14_100L
        private const val INITIAL = 80
        private const val OLD_FLOOR_SECONDS = 600L
        private const val LAST_RESORT_SECONDS = 24 * 3600L
    }
}
