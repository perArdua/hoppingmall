package com.hoppingmall.product.inventory.service

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.product.inventory.domain.repository.ExpiredReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Limit
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Duration
import java.time.LocalDateTime

@DisplayName("예약 링크 확인 잡의 묻는 순서와 마지막 기한")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ReservationLinkCheckJobTest {

    private val now = LocalDateTime.of(2027, 1, 2, 12, 0)
    private val rows = mutableListOf<Row>()
    private val restored = mutableMapOf<Long, Int>()
    private val asked = mutableListOf<List<String>>()
    private var linked = emptySet<String>()
    private var failsWith = emptySet<String>()
    private var omits = emptySet<String>()
    private var answersUpTo = Int.MAX_VALUE
    private var orderIsDown = false
    private val meterRegistry = SimpleMeterRegistry()
    private val jobsKeptForGauges = mutableListOf<ReservationLinkCheckJob>()

    @Test
    fun 답을_받지_못한_예약은_600초가_지나도_풀지_않고_다시_답하는_첫_주기에_연결된_것만_남긴다() {
        val kept = add(age = Duration.ofHours(3))
        val dropped = add(age = Duration.ofHours(3))
        linked = setOf(kept.rid)
        orderIsDown = true
        val job = job()

        val failing = (1..5).map { job.runCycle(now) }

        assertThat(failing).allMatch { it.failed && it.floor == 0 }
        assertThat(rows.map { it.status }).containsOnly("RESERVED")
        assertThat(restored).isEmpty()

        orderIsDown = false
        val recovered = job.runCycle(now)

        assertThat(recovered.linked).isEqualTo(1)
        assertThat(recovered.aborted).isEqualTo(1)
        assertThat(kept.status).isEqualTo("CLAIMED")
        assertThat(dropped.status).isEqualTo("EXPIRED")
        assertThat(restored).isEqualTo(mapOf(PRODUCT to 1))
    }

    @Test
    fun 답을_받지_못한_예약은_만든_지_24시간이_지난_것만_물어본_뒤에_푼다() {
        val old = add(age = Duration.ofHours(24).plusSeconds(1))
        val young = add(age = Duration.ofHours(24).minusSeconds(1))
        orderIsDown = true

        val result = job().runCycle(now)

        assertThat(asked.single()).containsExactlyInAnyOrder(old.rid, young.rid)
        assertThat(result.floor).isEqualTo(1)
        assertThat(old.status).isEqualTo("EXPIRED")
        assertThat(young.status).isEqualTo("RESERVED")
        assertThat(restored).isEqualTo(mapOf(PRODUCT to 1))
    }

    @Test
    fun 만든_지_24시간이_지났어도_연결됐다는_답을_받은_예약은_풀지_않는다() {
        val old = add(age = Duration.ofHours(30))
        linked = setOf(old.rid)

        val result = job().runCycle(now)

        assertThat(result.linked).isEqualTo(1)
        assertThat(result.floor).isZero()
        assertThat(old.status).isEqualTo("CLAIMED")
        assertThat(restored).isEmpty()
    }

    @Test
    fun 맨_앞_예약이_계속_실패하게_하고_주기마다_새_예약이_만료돼도_같은_묶음의_정상_예약은_열_주기_안에_모두_처리된다() {
        listOf(39 to 1, 499 to 2, 1_199 to 10).forEach { (mates, freshPerCycle) ->
            rows.clear()
            val failing = add(product = PRODUCT)
            failsWith = setOf(failing.rid)
            val healthy = (1..mates).map { add(product = PRODUCT + it % 20) }
            val job = job()

            repeat(10) { cycle ->
                repeat(freshPerCycle) { add(product = PRODUCT + (cycle + it) % 20) }
                job.runCycle(now)
            }

            assertThat(healthy.count { it.status == "RESERVED" }).describedAs("정상 %s개, 새 예약 %s개", mates, freshPerCycle).isZero()
            assertThat(failing.status).isEqualTo("RESERVED")
        }
    }

    @Test
    fun 실패하게_하는_예약이_여럿이어도_정상_예약은_많아야_여덟_번_함께_실패하고_모두_처리된다() {
        repeat(1_200) { add(product = PRODUCT + it / 400) }
        val failing = listOf(0, 1, 2, 250, 700, 1_199).map { rows[it] }
        failsWith = failing.map { it.rid }.toSet()
        val healthy = rows - failing.toSet()
        val job = job()

        repeat(9 * (failing.size + 1)) { cycle ->
            add(product = PRODUCT + cycle % 3)
            job.runCycle(now)
        }

        assertThat(healthy.map { it.status }).containsOnly("EXPIRED")
        assertThat(failing.map { it.status }).containsOnly("RESERVED")
        val failures = asked.filter { batch -> batch.any { it in failsWith } }.flatten().groupingBy { it }.eachCount()
        assertThat(healthy.maxOf { failures[it.rid] ?: 0 }).isLessThanOrEqualTo(8)
        assertThat(failing.map { failures.getValue(it.rid) }).allMatch { it > 8 }
    }

    @Test
    fun order가_한_번에_200개까지만_답하고_주기마다_새_예약이_만료돼도_밀린_예약은_스무_주기_안에_모두_처리된다() {
        answersUpTo = 200
        val waiting = (1..3_000).map { add(product = PRODUCT + it % 20) }
        val job = job()

        repeat(20) { cycle ->
            repeat(10) { add(product = PRODUCT + (cycle + it) % 20) }
            job.runCycle(now)
        }

        assertThat(waiting.map { it.status }).containsOnly("EXPIRED")
    }

    @Test
    fun order가_내려가_있다가_다시_답하면_밀린_예약을_작은_묶음으로_한_번씩만_물어_한_주기에_모두_처리한다() {
        repeat(1_200) { add() }
        orderIsDown = true
        val job = job()

        repeat(11) { job.runCycle(now) }

        assertThat(asked.map { it.size }).containsExactly(500, 500, 200, 250, 250, 250, 250, 100, 100, 125, 125)

        asked.clear()
        orderIsDown = false
        val recovered = job.runCycle(now)

        assertThat(recovered.aborted).isEqualTo(1_200)
        assertThat(asked.flatten()).doesNotHaveDuplicates().hasSize(1_200)
        assertThat(asked.size).isLessThanOrEqualTo(3 * 11)
        assertThat(rows.map { it.status }).containsOnly("EXPIRED")
    }

    @Test
    fun 답에_빠진_예약은_풀지_않고_그_수를_주기마다_한_줄로_남긴다() {
        val omitted = (1..3).map { add() }
        val answered = add()
        omits = omitted.map { it.rid }.toSet()
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger(ReservationLinkCheckJob::class.java) as Logger
        logger.addAppender(logs)

        val result = try {
            job(batchSize = 2).runCycle(now)
        } finally {
            logger.detachAppender(logs)
        }

        assertThat(result.failed).isFalse()
        assertThat(result.aborted).isEqualTo(1)
        assertThat(omitted.map { it.status }).containsOnly("RESERVED")
        assertThat(answered.status).isEqualTo("EXPIRED")
        assertThat(restored).isEqualTo(mapOf(PRODUCT to 1))
        assertThat(logs.list.map { it.formattedMessage }).containsExactly("연결 확인 답에 빠진 예약은 그대로 둠: n=3")
    }

    @Test
    fun 만료_시각이_같은_예약들은_번호_순서로_빠짐없이_한_번씩만_묻는다() {
        repeat(7) { add() }

        job(batchSize = 3).runCycle(now)

        assertThat(asked).containsExactly(
            rows.subList(0, 3).map { it.rid }, rows.subList(3, 6).map { it.rid }, rows.subList(6, 7).map { it.rid }
        )
    }

    @Test
    fun 답을_받지_못하는_동안_가장_오래_기다린_예약의_대기_시간을_지표로_낸다() {
        add(expiredFor = Duration.ofSeconds(700))
        add(expiredFor = Duration.ofSeconds(5))
        orderIsDown = true

        job().runCycle(now)

        assertThat(meterRegistry.get("inventory.linkcheck.queue_oldest_age_seconds").gauge().value()).isEqualTo(700.0)
    }

    @Test
    fun 붙잡는_시간이_order가_결제된_주문을_끝내는_23시간보다_길지_않으면_기동하지_않는다() {
        assertThatThrownBy { job(claimHours = 23) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("inventory.link-check.claim-hours")
        assertThatCode { job(claimHours = 24) }.doesNotThrowAnyException()
    }

    private fun add(
        product: Long = PRODUCT,
        age: Duration = Duration.ofSeconds(75),
        expiredFor: Duration = Duration.ofSeconds(60)
    ): Row = Row(rows.size + 1L, product, now.minus(expiredFor), now.minus(age)).also { rows.add(it) }

    private fun job(batchSize: Int = 500, claimHours: Long = 24) = ReservationLinkCheckJob(
        repository, buckets, port, transactionManager, meterRegistry, batchSize, 60_000, claimHours
    ).also { jobsKeptForGauges.add(it) }

    private val port = object : ReservationLinkPort {
        override fun check(reservationIds: List<String>): ReservationLinkPort.LinkResult {
            asked.add(reservationIds)
            check(!orderIsDown && reservationIds.size <= answersUpTo && reservationIds.none { it in failsWith }) { "연결 조회 실패" }
            val (linkedIds, others) = reservationIds.partition { it in linked }
            return ReservationLinkPort.LinkResult(linkedIds, others.filterNot { it in omits })
        }
    }

    private val transactionManager = mock<PlatformTransactionManager> {
        on { getTransaction(any()) } doAnswer { SimpleTransactionStatus() }
    }

    private val buckets = mock<BucketStockService> {
        on { restore(any(), any()) } doAnswer { restored.merge(it.getArgument(0), it.getArgument(1), Int::plus); Unit }
    }

    private fun waiting(now: LocalDateTime) = rows.filter { it.status == "RESERVED" && it.expiresAt < now }

    private fun setStatus(ids: List<Long>, status: String): Int =
        rows.filter { it.id in ids }.onEach { it.status = status }.size

    private val repository = mock<InventoryReservationRepository> {
        on { oldestExpiredExpiresAt(any()) } doAnswer { call -> waiting(call.getArgument(0)).minOfOrNull { it.expiresAt } }
        on { findClaimedExpiredBefore(any(), any()) } doReturn emptyList()
        on { countExpiredGroupByProduct(any()) } doAnswer { call ->
            waiting(call.getArgument(0)).groupBy { it.product }.map { (product, held) -> arrayOf<Any>(product, held.size) }
        }
        on { findExpiredAfter(any(), any(), any(), any(), any()) } doAnswer { call ->
            val afterExpiresAt = call.getArgument<LocalDateTime>(2)
            val afterId = call.getArgument<Long>(3)
            waiting(call.getArgument(1))
                .filter { it.product == call.getArgument<Long>(0) }
                .filter { it.expiresAt > afterExpiresAt || it.expiresAt == afterExpiresAt && it.id > afterId }
                .sortedWith(compareBy({ it.expiresAt }, { it.id }))
                .take(call.getArgument<Limit>(4).max())
                .map { ExpiredReservation(it.id, it.product, it.rid, it.expiresAt) }
        }
        on { findReservedCreatedBefore(any(), any()) } doAnswer { call ->
            rows.filter { it.status == "RESERVED" && it.createdAt < call.getArgument<LocalDateTime>(0) }
                .take(call.getArgument(1)).map { arrayOf<Any>(it.rid, it.product) }
        }
        on { findIdsByReservationIdIn(any()) } doAnswer { call ->
            val rids = call.getArgument<List<String>>(0).toSet()
            rows.filter { it.rid in rids }.map { it.id }
        }
        on { lockByIds(any()) } doAnswer { call ->
            val ids = call.getArgument<List<Long>>(0).toSet()
            rows.filter { it.id in ids }.map { arrayOf<Any>(it.id, 1, it.status) }
        }
        on { claimLockedByIds(any(), any(), any()) } doAnswer { setStatus(it.getArgument(0), "CLAIMED") }
        on { expireLockedByIds(any(), any()) } doAnswer { setStatus(it.getArgument(0), "EXPIRED") }
    }

    private class Row(val id: Long, val product: Long, val expiresAt: LocalDateTime, val createdAt: LocalDateTime) {
        val rid = "r-$id"
        var status = "RESERVED"
    }

    private companion object {
        const val PRODUCT = 1L
    }
}
