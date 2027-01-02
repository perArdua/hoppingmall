package com.hoppingmall.product.inventory.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.common.grpc.GrpcRequestContextKeys
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.BatchReserveStockResponse.OutcomeCase
import com.hoppingmall.product.grpc.GrpcInventoryCommandService
import com.hoppingmall.product.grpc.GrpcProductQueryService
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.reserveRequest
import com.hoppingmall.product.grpc.ProductIdRequest
import com.hoppingmall.product.grpc.ProductQueryServiceGrpc
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.MetadataUtils
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@DisplayName("gRPC로 받은 재고 예약 MySQL 통합 테스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcReserveMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var service: GrpcInventoryCommandService

    @Autowired
    private lateinit var queryService: GrpcProductQueryService

    @Autowired
    private lateinit var gate: InventoryReservationGate

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @Autowired
    private lateinit var webApplicationContext: WebApplicationContext

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    private val wire = Wire()
    private var reserveThreads = 4
    private val server by lazy {
        InventoryCommandTestServer(service, queryService, reserveThreads = reserveThreads, outerInterceptors = listOf(wire))
    }

    @AfterEach
    fun stopServer() {
        wire.close()
        server.close()
    }

    enum class Case(val key: String, val items: List<Pair<Long, Int>>, val code: String) {
        SOLD_OUT("case", listOf(PRODUCT to 81), "INV002"),
        KEY_CONFLICT("used", listOf(PRODUCT to 2), "INV009"),
        ZERO_QUANTITY("case", listOf(PRODUCT to 0), "INV007"),
        NEGATIVE_QUANTITY("case", listOf(PRODUCT to -1), "INV007"),
        MISSING_PRODUCT_ID("case", listOf(0L to 1), "INV001"),
        UNKNOWN_PRODUCT("case", listOf(UNKNOWN to 1), "INV001"),
        ONE_OF_TWO_UNKNOWN("case", listOf(PRODUCT to 1, UNKNOWN to 1), "INV001"),
        EMPTY_KEY("", listOf(PRODUCT to 1), "INV010"),
        BLANK_KEY(" ", listOf(PRODUCT to 1), "INV010"),
        TOO_LONG_KEY("k".repeat(65), listOf(PRODUCT to 1), "INV010"),
        SAME_PRODUCT_TWICE("case", listOf(PRODUCT to 1, PRODUCT to 1), "C003")
    }

    @ParameterizedTest
    @EnumSource(Case::class)
    fun 거절하는_이유의_코드가_HTTP와_같고_재고와_예약이_그대로다(case: Case) {
        seed(PRODUCT)
        reserve("used", PRODUCT to 1)

        assertThat(codeOverHttp(case)).isEqualTo(case.code)
        assertThat(codeOverGrpc(case)).isEqualTo(case.code)

        assertThat(stock(PRODUCT)).isEqualTo(TOTAL - 1)
        assertThat(reservationCount()).isEqualTo(1)
    }

    @Test
    fun 담긴_상품이_없는_예약에_HTTP는_빈_성공으로_답하고_gRPC는_잘못된_요청으로_거절한다() {
        val refused = assertThrows<StatusRuntimeException> { reserve("empty") }

        assertThat(http("batch-reserve", emptyList<Any>(), "X-Reservation-Request-Key" to "empty")).isEqualTo("{}")
        assertThat(refused.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(refused.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("C001")
    }

    @Test
    fun 길이가_64자인_요청_키는_받는다() {
        seed(PRODUCT)

        assertThat(reserve("k".repeat(64), PRODUCT to 1).outcomeCase).isEqualTo(OutcomeCase.RESERVED)
    }

    @Test
    fun 기한이_6초인_예약은_보낸_때부터_15초에_만료되고_기한이_없으면_600초다() {
        seed(PRODUCT)

        val sentAt = System.currentTimeMillis()
        reserve("with-deadline", PRODUCT to 1, deadline = Duration.ofSeconds(6))
        val answeredAt = System.currentTimeMillis()
        reserve("without-deadline", PRODUCT to 1, deadline = null)

        assertThat(expiresAtMillis("with-deadline")).isBetween(sentAt + 14_900, answeredAt + 15_000)
        assertThat(expiresAtMillis("without-deadline") - createdAtMillis("without-deadline")).isEqualTo(600_000)
    }

    @Test
    fun 예약을_쓰는_SQL에_부른_쪽의_추적_값과_사용자가_붙는다() {
        seed(PRODUCT)
        val headers = Metadata().apply {
            put(GrpcRequestContextKeys.TRACE_ID, TRACE_ID)
            put(GrpcRequestContextKeys.USER_ID, "42")
        }

        server.stub().withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
            .batchReserveStock(reserveRequest("traced", PRODUCT to 1))

        val written = jdbcTemplate.queryForList(
            "SELECT SQL_TEXT FROM performance_schema.events_statements_history WHERE SQL_TEXT LIKE ?",
            String::class.java, "/* traceId=$TRACE_ID userId=42 */ %"
        )
        assertThat(written).anySatisfy { assertThat(it).contains("INSERT INTO inventory_reservations") }
    }

    @Test
    fun 커밋한_뒤_답이_늦어_부른_쪽이_떠나면_같은_키로_다시_보낸_요청이_첫_예약을_받는다() {
        seed(PRODUCT)
        wire.holdNextAnswer()

        val gaveUp = assertThrows<StatusRuntimeException> { reserve(KEY, PRODUCT to 3, deadline = Duration.ofSeconds(4)) }
        val committed = reservationIds(KEY)
        val resent = reserve(KEY, PRODUCT to 3, deadline = Duration.ofSeconds(6))

        assertThat(gaveUp.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        assertThat(committed).hasSize(1)
        assertThat(resent.reserved.reservationsList.map { it.reservationId }).isEqualTo(committed)
        assertThat(reservationIds(KEY)).isEqualTo(committed)
        assertThat(stock(PRODUCT)).isEqualTo(TOTAL - 3)
    }

    @Test
    fun 잠금을_기다리다_부른_쪽이_떠난_예약은_롤백되고_같은_키로_다시_보낸_요청이_한_번만_예약한다() {
        seed(PRODUCT)
        val exceededBefore = rejected("budget_exceeded")

        withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT)
            val gaveUp = assertThrows<StatusRuntimeException> { reserve(KEY, PRODUCT to 3, deadline = Duration.ofSeconds(3)) }
            assertThat(gaveUp.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
            assertThat(lockWaitCount(BUCKETS)).isPositive()
        }
        await().atMost(Duration.ofSeconds(15)).until { server.pools.openCalls().isEmpty() }

        assertThat(rejected("budget_exceeded") - exceededBefore).isEqualTo(1.0)
        assertThat(reservationCount()).isZero()
        assertThat(stock(PRODUCT)).isEqualTo(TOTAL)

        assertThat(reserve(KEY, PRODUCT to 3).outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(reservationIds(KEY)).hasSize(1)
        assertThat(stock(PRODUCT)).isEqualTo(TOTAL - 3)
    }

    @Test
    fun 예산이_이미_끝난_채_온_예약은_만들지_않고_예산_초과로_답하지만_같은_키의_예약은_돌려준다() {
        seed(PRODUCT)
        val reserved = reserve(KEY, PRODUCT to 3)

        wire.timeLeftOnArrival = Duration.ofMillis(950)
        val refused = reserve("spent", PRODUCT to 3)
        val replayed = reserve(KEY, PRODUCT to 3)

        assertThat(refused.outcomeCase).isEqualTo(OutcomeCase.BUDGET_EXCEEDED)
        assertThat(reservationIds("spent")).isEmpty()
        assertThat(replayed).isEqualTo(reserved)
        assertThat(stock(PRODUCT)).isEqualTo(TOTAL - 3)
    }

    @Test
    fun 예약_스레드가_모두_잠금을_기다려도_상품_조회와_HTTP로_온_확정은_답하고_줄을_선_예약은_뒤에_끝난다() {
        seed(PRODUCT)
        seed(FREE_PRODUCT)
        reserveThreads = 2
        val confirmable = reservationIdOf(reserve("confirmable", FREE_PRODUCT to 1))
        val (waiting, queued) = withConnectionOutsidePool { holder ->
            lockBuckets(holder, PRODUCT)
            val waiting = List(2) { executor.submit<BatchReserveStockResponse> { reserve("waiting-$it", PRODUCT to 1, deadline = null) } }
            await().atMost(Duration.ofSeconds(10)).until { lockWaitCount(BUCKETS) >= 2L }
            val queued = executor.submit<BatchReserveStockResponse> { reserve("queued", FREE_PRODUCT to 1, deadline = null) }
            await().atMost(Duration.ofSeconds(10))
                .until { server.pools.executors.getValue(InventoryCommandTestServer.RESERVE_POOL).queue.size == 1 }

            assertThat(queryStatus()).isEqualTo(Status.Code.NOT_FOUND)
            assertThat(confirmOverHttp(confirmable)).contains("true")
            assertThat(waiting + queued).noneMatch { it.isDone }
            waiting to queued
        }

        assertThat((waiting + queued).map { it.get(20, TimeUnit.SECONDS).outcomeCase }).containsOnly(OutcomeCase.RESERVED)
        assertThat(stock(PRODUCT)).isEqualTo(TOTAL - 2)
        assertThat(stock(FREE_PRODUCT)).isEqualTo(TOTAL - 2)
    }

    @Test
    fun 허가보다_많이_몰려도_거절하지_않고_먼저_온_예약_가운데_함께_처리되던_예약만_늦게_온_예약에_밀릴_수_있다() {
        seed(PRODUCT)
        reserveThreads = 12
        val arrivals = whileAllPermitsAreTaken {
            arriveInOrder(List(BUYERS) { QUANTITY })
        }

        val outcomes = arrivals.map { it.get(20, TimeUnit.SECONDS).outcomeCase }

        assertThat(outcomes).containsOnly(OutcomeCase.RESERVED, OutcomeCase.SOLD_OUT)
        assertThat(outcomes.count { it == OutcomeCase.RESERVED }).isEqualTo(TOTAL / QUANTITY)
        assertThat(outcomes.take(TOTAL / QUANTITY).count { it == OutcomeCase.SOLD_OUT }).isLessThan(PERMITS)
        assertThat(stock(PRODUCT)).isZero()
        assertThat(gate.waiting()).isZero()
    }

    @Test
    fun 남은_재고보다_많이_원하는_예약만_줄에서_재고_부족을_듣고_살_수_있는_예약은_차례를_기다려_산다() {
        seed(PRODUCT)
        reserveThreads = 12
        val quantities = List(PERMITS) { 1 } + listOf(TOTAL, TOTAL, 1, TOTAL, 1)
        val arrivals = whileAllPermitsAreTaken { arriveInOrder(quantities) }
        val outcomes = quantities.zip(arrivals.map { it.get(20, TimeUnit.SECONDS).outcomeCase })

        assertThat(outcomes.filter { it.first == 1 }.map { it.second }).containsOnly(OutcomeCase.RESERVED)
        assertThat(outcomes.filter { it.first == TOTAL }.map { it.second }).containsOnly(OutcomeCase.SOLD_OUT)
        assertThat(stock(PRODUCT)).isEqualTo(TOTAL - PERMITS - 2)
    }

    @Test
    fun 재고가_모자라면_결제를_기다리는_예약의_수량만_세어_돌아올_수_있는지_답한다() {
        seed(HELD_PRODUCT)
        val held = reservationIdOf(reserve("held", HELD_PRODUCT to 30))
        val paid = reservationIdOf(reserve("paid", HELD_PRODUCT to 50))
        service.let { runBlocking { it.batchConfirmReservations(InventoryCommandTestServer.confirmRequest(paid)) } }

        val waiting = reserve("late", HELD_PRODUCT to 30).soldOut.shortStocksList.single()
        val tooMany = reserve("too-many", HELD_PRODUCT to 31).soldOut.shortStocksList.single()
        jdbcTemplate.update("UPDATE inventory_reservations SET status = 'CLAIMED' WHERE reservation_id = ?", held)
        val claimed = reserve("later", HELD_PRODUCT to 31).soldOut.shortStocksList.single()
        service.let { runBlocking { it.batchConfirmReservations(InventoryCommandTestServer.confirmRequest(held)) } }
        val gone = reserve("last", HELD_PRODUCT to 31).soldOut.shortStocksList.single()

        assertThat(waiting.heldQuantity to waiting.mayReturn).isEqualTo(30L to true)
        assertThat(waiting.heldUntilEpochMillis).isEqualTo(createdAtMillis("held") + 1_040_000)
        assertThat(tooMany.heldQuantity to tooMany.mayReturn).isEqualTo(30L to false)
        assertThat(claimed.heldQuantity to claimed.mayReturn).isEqualTo(30L to false)
        assertThat(gone.heldQuantity to gone.mayReturn).isEqualTo(0L to false)
        assertThat(gone.hasHeldUntilEpochMillis()).isFalse()
    }

    private fun <T> whileAllPermitsAreTaken(block: () -> T): T {
        val holders = List(gate.permits) { gate.lineUp(mapOf(PRODUCT to 1)) }
        return try {
            block()
        } finally {
            holders.forEach(gate::leave)
        }
    }

    private fun arriveInOrder(quantities: List<Int>): List<Future<BatchReserveStockResponse>> = quantities.mapIndexed { index, quantity ->
        executor.submit<BatchReserveStockResponse> { reserve("arrival-$index", PRODUCT to quantity) }.also {
            await().pollInterval(Duration.ofMillis(2)).atMost(Duration.ofSeconds(10)).until { gate.waiting() == index + 1 }
        }
    }

    private fun reserve(
        key: String,
        vararg items: Pair<Long, Int>,
        deadline: Duration? = Duration.ofSeconds(20)
    ): BatchReserveStockResponse = send(reserveRequest(key, *items), deadline)

    private fun send(request: BatchReserveStockRequest, deadline: Duration?): BatchReserveStockResponse =
        server.stub(deadline).batchReserveStock(request)

    private fun codeOverGrpc(case: Case): String = try {
        when (val outcome = reserve(case.key, *case.items.toTypedArray()).outcomeCase) {
            OutcomeCase.SOLD_OUT -> "INV002"
            OutcomeCase.KEY_CONFLICT -> "INV009"
            else -> outcome.name
        }
    } catch (e: StatusRuntimeException) {
        e.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)!!
    }

    private fun codeOverHttp(case: Case): String = objectMapper.readTree(
        http("batch-reserve", case.items.map { mapOf("product_id" to it.first, "quantity" to it.second) }, "X-Reservation-Request-Key" to case.key)
    ).path("code").asText()

    private fun confirmOverHttp(reservationId: String): String = http("reservations/batch-confirm", listOf(reservationId))

    private fun http(path: String, body: Any, vararg headers: Pair<String, String>): String {
        val mockMvc: MockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build()
        return mockMvc.post("/internal/api/v1/inventory/$path") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(body)
            header("X-Internal-Token", internalToken)
            headers.forEach { (name, value) -> header(name, value) }
        }.andReturn().response.contentAsString
    }

    private fun queryStatus(): Status.Code =
        assertThrows<StatusRuntimeException> {
            ProductQueryServiceGrpc.newBlockingStub(server.channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                .findProductById(ProductIdRequest.newBuilder().setProductId(UNKNOWN).build())
        }.status.code

    private fun seed(productId: Long) = repeat(BUCKET_COUNT) { bucketNo ->
        jdbcTemplate.update(
            "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
            productId, bucketNo, TOTAL / BUCKET_COUNT
        )
    }

    private fun lockBuckets(connection: Connection, productId: Long) =
        connection.prepareStatement("SELECT * FROM inventory_buckets WHERE product_id = ? FOR UPDATE").use {
            it.setLong(1, productId)
            it.executeQuery().close()
        }

    private fun reservationIdOf(response: BatchReserveStockResponse): String =
        response.reserved.reservationsList.single().reservationId

    private fun stock(productId: Long): Int =
        jdbcTemplate.queryForObject("SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, productId)!!

    private fun reservationCount(): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM inventory_reservations", Int::class.java)!!

    private fun reservationIds(key: String): List<String> =
        jdbcTemplate.queryForList("SELECT reservation_id FROM inventory_reservations WHERE request_key = ?", String::class.java, key)

    private fun expiresAtMillis(key: String): Long = timeOf("expires_at", key)

    private fun createdAtMillis(key: String): Long = timeOf("created_at", key)

    private fun timeOf(column: String, key: String): Long =
        jdbcTemplate.queryForObject("SELECT $column FROM inventory_reservations WHERE request_key = ?", Timestamp::class.java, key)!!.time

    private fun rejected(reason: String): Double =
        meterRegistry.get("inventory.command.rejected").tags("command", "reserve", "reason", reason).counter().count()

    private class Wire : ServerInterceptor, AutoCloseable {
        private val hold = AtomicBoolean()
        private val released = CountDownLatch(1)
        private val scheduler = Executors.newSingleThreadScheduledExecutor()

        @Volatile
        var timeLeftOnArrival: Duration? = null

        fun holdNextAnswer() = hold.set(true)

        override fun close() {
            released.countDown()
            scheduler.shutdownNow()
        }

        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> {
            val timeLeft = timeLeftOnArrival ?: return next.startCall(HeldAnswerCall(call), headers)
            val context = Context.current().withDeadlineAfter(timeLeft.toMillis(), TimeUnit.MILLISECONDS, scheduler)
            return Contexts.interceptCall(context, call, headers, next)
        }

        private inner class HeldAnswerCall<ReqT, RespT>(
            call: ServerCall<ReqT, RespT>
        ) : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
            override fun sendMessage(message: RespT) {
                if (hold.getAndSet(false)) released.await(30, TimeUnit.SECONDS)
                super.sendMessage(message)
            }
        }
    }

    companion object {
        private const val PRODUCT = 21_001L
        private const val FREE_PRODUCT = 21_002L
        private const val HELD_PRODUCT = 21_003L
        private const val UNKNOWN = 21_999L
        private const val BUCKET_COUNT = 8
        private const val TOTAL = 80
        private const val PERMITS = 8
        private const val BUYERS = 28
        private const val QUANTITY = 4
        private const val KEY = "order-attempt"
        private const val BUCKETS = "inventory_buckets"
        private const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
    }
}
