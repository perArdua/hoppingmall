package com.hoppingmall.product.inventory.service

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.TerminalCheckResponse
import com.hoppingmall.product.grpc.GrpcOrderTerminalCheckAdapter
import com.hoppingmall.product.inventory.port.ExpectedTerminalChecks
import com.hoppingmall.product.inventory.port.GrpcQueryCallee
import com.hoppingmall.product.inventory.port.GrpcReply
import com.hoppingmall.product.inventory.port.OrderTerminalCheckPort
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.ResultSet
import java.time.LocalDateTime

@DisplayName("gRPC로 주문 끝남을 묻는 확정 예약 정리")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class ConfirmedReservationCleanupJobTest {

    private val server = ExpectedTerminalChecks("test-internal-token")
    private var rows = ConfirmedRows(listOf("old-1", "old-2", "old-3", "old-4", "old-5"))
    private val meterRegistry = SimpleMeterRegistry()
    private val logger = LoggerFactory.getLogger(ConfirmedReservationCleanupJob::class.java) as Logger
    private val logs = ListAppender<ILoggingEvent>().apply { start() }

    @BeforeEach
    fun collectLogs() {
        logger.addAppender(logs)
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(logs)
        server.close()
    }

    @Test
    fun 끝난_예약만_지우고_취소된_주문의_예약과_끝나지_않은_예약은_남긴다() {
        expectCheck(listOf("old-1", "old-2", "old-3"), answer(listOf("old-1", "old-2"), listOf("old-2")))
        expectCheck(listOf("old-4", "old-5"), answer(listOf("old-4"), emptyList()))

        val result = job(server.adapter, batchSize = 3).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).containsExactly("old-2", "old-3", "old-5")
        assertThat(result).isEqualTo(ConfirmedReservationCleanupJob.CleanupResult(asked = 5, deleted = 2, failed = false, skipped = 1))
        assertThat(meterRegistry.meters.map { it.id.getTag("reason") }).containsExactly("cancelled_order")
        assertThat(skippedCount()).isEqualTo(1.0)
    }

    @Test
    fun 취소된_예약이_로그에_싣는_열_개를_넘어도_모두_남기고_모두_센다() {
        val ids = (1..24).map { "old-$it" }
        val cancelled = ids.filterIndexed { index, _ -> index % 2 == 0 }
        rows = ConfirmedRows(ids)
        expectCheck(ids, answer(ids.reversed(), cancelled.reversed()))

        val result = job(server.adapter, batchSize = 500).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).isEqualTo(cancelled)
        assertThat(result).isEqualTo(ConfirmedReservationCleanupJob.CleanupResult(asked = 24, deleted = 12, failed = false, skipped = 12))
        assertThat(skippedCount()).isEqualTo(12.0)
    }

    @Test
    fun 끝난_예약이_하나뿐이고_취소된_것이면_남긴다() {
        expectCheck(rows.remaining, answer(listOf("old-3"), listOf("old-3")))

        val result = job(server.adapter, batchSize = 500).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).hasSize(5)
        assertThat(result).isEqualTo(ConfirmedReservationCleanupJob.CleanupResult(asked = 5, deleted = 0, failed = false, skipped = 1))
        assertThat(skippedCount()).isEqualTo(1.0)
    }

    @Test
    fun 가득_찬_500개가_모두_취소된_예약이면_모두_남기고_다음_쪽을_마저_정리한다() {
        val ids = (1..502).map { "old-$it" }
        rows = ConfirmedRows(ids)
        expectCheck(ids.take(500), answer(ids.take(500), ids.take(500)))
        expectCheck(ids.drop(500), answer(listOf("old-501"), emptyList()))

        val result = job(server.adapter, batchSize = 500).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).isEqualTo(ids - "old-501")
        assertThat(result).isEqualTo(ConfirmedReservationCleanupJob.CleanupResult(asked = 502, deleted = 1, failed = false, skipped = 500))
        assertThat(skippedCount()).isEqualTo(500.0)
    }

    @Test
    fun 묻지_않은_예약이나_끝나지_않은_예약이_취소_목록에_있어도_지우고_세는_것이_달라지지_않는다() {
        expectCheck(rows.remaining, answer(listOf("old-1", "old-2", "not-asked-1"), listOf("not-asked-1", "not-asked-2", "old-4", "old-2")))

        val result = job(server.adapter, batchSize = 500).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).containsExactly("old-2", "old-3", "old-4", "old-5")
        assertThat(result).isEqualTo(ConfirmedReservationCleanupJob.CleanupResult(asked = 5, deleted = 1, failed = false, skipped = 1))
        assertThat(skippedCount()).isEqualTo(1.0)
    }

    @Test
    fun 남은_예약이_배치_크기에_딱_맞게_끝나면_더_묻지_않는다() {
        expectCheck(rows.remaining, answer(rows.remaining, emptyList()))

        val result = job(server.adapter, batchSize = 5).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).isEmpty()
        assertThat(result).isEqualTo(ConfirmedReservationCleanupJob.CleanupResult(asked = 5, deleted = 5, failed = false, skipped = 0))
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code::class, names = ["OK"], mode = EnumSource.Mode.EXCLUDE)
    fun order가_실패로_답하면_그_배치부터_지우지_않고_멈추며_상태를_로그에_남긴다(code: Status.Code) {
        expectCheck(listOf("old-1", "old-2"), answer(listOf("old-1", "old-2"), emptyList()))
        expectCheck(listOf("old-3", "old-4"), GrpcQueryCallee.ending(code.toStatus().withDescription("stub")))

        val result = job(server.adapter, batchSize = 2).cleanUp(LocalDateTime.now())

        server.verify()
        assertThat(rows.remaining).containsExactly("old-3", "old-4", "old-5")
        assertThat(result.failed).isTrue()
        assertThat(logs.list.single().formattedMessage).contains("이번 주기 중단: asked=4, deleted=2").contains("$code: stub")
    }

    @Test
    fun order에_연결하지_못하면_아무것도_지우지_않고_연결_실패의_원인까지_로그에_남긴다() {
        val channel = NettyChannelBuilder.forAddress("127.0.0.1", 1).usePlaintext().build()

        val result = try {
            job(GrpcOrderTerminalCheckAdapter(OrderQueryServiceGrpc.newBlockingStub(channel)), batchSize = 5).cleanUp(LocalDateTime.now())
        } finally {
            channel.shutdownNow()
        }

        assertThat(rows.remaining).hasSize(5)
        assertThat(result.failed).isTrue()
        assertThat(logs.list.single().throwableProxy.cause.message).contains("127.0.0.1:1")
    }

    private fun job(port: OrderTerminalCheckPort, batchSize: Int): ConfirmedReservationCleanupJob =
        ConfirmedReservationCleanupJob(
            rows,
            port,
            ConfirmedReservationCleanupProperties().apply { this.batchSize = batchSize },
            meterRegistry
        )

    private fun skippedCount(): Double =
        meterRegistry.get("inventory.reservation.confirmed_cleanup.skipped").counter().count()

    private fun expectCheck(reservationIds: List<String>, reply: GrpcReply) =
        server.expect({ asked -> assertThat(asked).isEqualTo(reservationIds) }, reply)

    private fun answer(terminalIds: List<String>, cancelledIds: List<String>): GrpcReply = GrpcQueryCallee.answering(
        TerminalCheckResponse.newBuilder()
            .addAllTerminalReservationIds(terminalIds)
            .addAllCancelledReservationIds(cancelledIds)
            .build()
            .toByteArray()
    )

    private class ConfirmedRows(reservationIds: List<String>) : JdbcTemplate() {

        private val rows = reservationIds.mapIndexed { index, reservationId -> index + 1L to reservationId }.toMap(LinkedHashMap())

        val remaining: List<String>
            get() = rows.values.toList()

        override fun <T> query(sql: String, rowMapper: RowMapper<T>, vararg args: Any?): List<T> =
            rows.filterKeys { it > args[1] as Long }.entries.take(args[2] as Int).mapIndexed { index, (id, reservationId) ->
                val row = mock<ResultSet> {
                    on { getLong("id") } doReturn id
                    on { getString("reservation_id") } doReturn reservationId
                }
                rowMapper.mapRow(row, index)!!
            }

        override fun update(sql: String, vararg args: Any?): Int {
            val ids = args.dropLast(1)
            check(ids.isNotEmpty()) { "IN ()은 MySQL에서 문법 오류다" }
            return ids.count { rows.remove(it as Long) != null }
        }
    }
}
