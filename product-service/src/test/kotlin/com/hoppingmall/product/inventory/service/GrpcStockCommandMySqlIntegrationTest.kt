package com.hoppingmall.product.inventory.service

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.GrpcInventoryCommandService
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.cancelConfirmedRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.cancelRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.confirmRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.increaseRequest
import com.hoppingmall.product.grpc.InventoryCommandTestServer.Companion.reserveRequest
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

@DisplayName("gRPC로 받은 재고 확정·취소·증가 MySQL 통합 테스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcStockCommandMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var service: GrpcInventoryCommandService

    @Autowired
    private lateinit var webApplicationContext: WebApplicationContext

    @Value("\${internal.service.token}")
    private lateinit var internalToken: String

    private val requestKey = "increase-${UUID.randomUUID()}"
    private val server by lazy { InventoryCommandTestServer(service) }

    @BeforeEach
    fun seed() = repeat(BUCKET_COUNT) { bucketNo ->
        jdbcTemplate.update(
            "INSERT INTO inventory_buckets (product_id, bucket_no, stock_quantity) VALUES (?, ?, ?)",
            PRODUCT, bucketNo, TOTAL / BUCKET_COUNT
        )
    }

    @AfterEach
    fun stopServer() = server.close()

    @Test
    fun 확정한_예약은_다시_확정해도_확정함이고_확정된_예약_취소로만_재고가_돌아온다() {
        val reservation = reserve("key-1", 3)

        assertThat(server.stub().batchConfirmReservations(confirmRequest(reservation)).hasConfirmed()).isTrue()
        assertThat(server.stub().batchConfirmReservations(confirmRequest(reservation)).hasConfirmed()).isTrue()
        repeat(2) {
            assertThat(server.stub().batchCancelConfirmedReservations(cancelConfirmedRequest(reservation)).hasDone()).isTrue()
        }

        assertThat(stock()).isEqualTo(TOTAL)
    }

    @Test
    fun 취소한_예약과_없는_예약은_확정할_수_없다고_답하고_취소는_한_번만_재고를_돌려준다() {
        val reservation = reserve("key-1", 3)

        repeat(2) { assertThat(server.stub().batchCancelReservations(cancelRequest(reservation)).hasDone()).isTrue() }

        assertThat(stock()).isEqualTo(TOTAL)
        assertThat(server.stub().batchConfirmReservations(confirmRequest(reservation)).hasNotConfirmable()).isTrue()
        assertThat(server.stub().batchConfirmReservations(confirmRequest("unknown")).hasNotConfirmable()).isTrue()
    }

    @Test
    fun 같은_요청_키의_증가는_HTTP와_gRPC로_번갈아_와도_한_번만_늘린다() {
        increaseOverHttp(requestKey, 3)
        server.stub().increaseStock(increaseRequest(PRODUCT, 3, requestKey))
        assertThat(stock()).isEqualTo(TOTAL + 3)

        server.stub().increaseStock(increaseRequest(PRODUCT, 2, "$requestKey-2"))
        increaseOverHttp("$requestKey-2", 2)
        assertThat(stock()).isEqualTo(TOTAL + 5)
    }

    @Test
    fun 같은_요청_키의_증가가_동시에_와도_모두_성공으로_답하고_한_번만_늘린다() {
        val increasing = List(4) {
            executor.submit(Callable { server.stub().increaseStock(increaseRequest(PRODUCT, 3, requestKey)) })
        }

        increasing.forEach { it.get(20, TimeUnit.SECONDS) }

        assertThat(stock()).isEqualTo(TOTAL + 3)
    }

    @Test
    fun 거절한_증가는_재고도_요청_키도_남기지_않는다() {
        assertThat(codeOf { server.stub().increaseStock(increaseRequest(PRODUCT, 0, requestKey)) }).isEqualTo("INV008")
        assertThat(codeOf { server.stub().increaseStock(increaseRequest(PRODUCT, 3, "")) }).isEqualTo("IRK001")

        assertThat(stock()).isEqualTo(TOTAL)
        server.stub().increaseStock(increaseRequest(PRODUCT, 3, requestKey))
        assertThat(stock()).isEqualTo(TOTAL + 3)
    }

    private fun reserve(key: String, quantity: Int): String =
        server.stub().batchReserveStock(reserveRequest(key, PRODUCT to quantity)).reserved.reservationsList.single().reservationId

    private fun codeOf(call: () -> Any): String? =
        assertThrows<StatusRuntimeException> { call() }.trailers!!.get(GrpcErrorTrailers.ERROR_CODE)

    private fun increaseOverHttp(key: String, quantity: Int) {
        val response = MockMvcBuilders.webAppContextSetup(webApplicationContext).build()
            .post("/internal/api/v1/inventory/$PRODUCT/increase?quantity=$quantity") {
                contentType = MediaType.APPLICATION_JSON
                header("X-Internal-Token", internalToken)
                header("X-Request-Key", key)
            }.andReturn().response
        assertThat(response.status).isEqualTo(200)
    }

    private fun stock(): Int =
        jdbcTemplate.queryForObject("SELECT SUM(stock_quantity) FROM inventory_buckets WHERE product_id = ?", Int::class.java, PRODUCT)!!

    companion object {
        private const val PRODUCT = 21_101L
        private const val BUCKET_COUNT = 8
        private const val TOTAL = 80
    }
}
