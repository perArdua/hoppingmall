package com.hoppingmall.order.port

import com.hoppingmall.idempotency.IdempotencyConflictException
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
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
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

@DisplayName("주문 재고 예약의 거절 응답 해석")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OrderStockReservationTest {

    @Mock
    private lateinit var inventoryCommandPort: InventoryCommandPort

    private lateinit var reservation: OrderStockReservation

    @BeforeEach
    fun setUp() {
        IdempotencyRequestContext.clear()
        reservation = OrderStockReservation(inventoryCommandPort)
    }

    @AfterEach
    fun tearDown() {
        IdempotencyRequestContext.clear()
    }

    @Test
    fun 예약에_성공하면_포트가_준_상품별_예약_id를_그대로_돌려준다() {
        whenever(inventoryCommandPort.batchReserveStock(ITEMS)).thenReturn(mapOf(100L to "rsv-1"))

        assertThat(reservation.reserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))
    }

    @Test
    fun 재고_부족_400_INV002는_409_ORD007_재고_부족으로_바꾼다() {
        doThrow(clientError(HttpStatus.BAD_REQUEST, errorBody("INV002"))).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

        assertThatThrownBy { reservation.reserveStock(ITEMS) }
            .isInstanceOfSatisfying(OrderOutOfStockException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("ORD007")
                assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            }
    }

    @Test
    fun 재고_부족이_아니거나_오류_코드를_읽을_수_없는_400은_받은_예외를_그대로_던진다() {
        listOf(errorBody("INV007"), errorBody("C001"), "<html>bad request</html>", "").forEach { body ->
            val badRequest = clientError(HttpStatus.BAD_REQUEST, body)
            doThrow(badRequest).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }.describedAs("body=%s", body).isSameAs(badRequest)
        }
    }

    @Test
    fun 혼잡_429와_예산_초과_429는_ORD008_주문_혼잡으로_바꾼다() {
        listOf(errorBody("INV005"), errorBody("INV006"), "").forEach { body ->
            doThrow(clientError(HttpStatus.TOO_MANY_REQUESTS, body)).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }
                .describedAs("body=%s", body)
                .isInstanceOfSatisfying(OrderBusyException::class.java) {
                    assertThat(it.errorCode.code).isEqualTo("ORD008")
                    assertThat(it.errorCode.status).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                }
        }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_409는_IDEM002_멱등_충돌로_바꾼다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        doThrow(clientError(HttpStatus.CONFLICT, errorBody("INV009"))).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

        assertThatThrownBy { reservation.reserveStock(ITEMS) }
            .isInstanceOfSatisfying(IdempotencyConflictException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("IDEM002")
                assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_409는_요청_키_충돌이_아닌_오류_코드나_빈_본문이어도_IDEM002_멱등_충돌로_바꾼다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        listOf(errorBody("INV004"), errorBody("C002"), "").forEach { body ->
            doThrow(clientError(HttpStatus.CONFLICT, body)).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }
                .describedAs("body=%s", body)
                .isInstanceOfSatisfying(IdempotencyConflictException::class.java) {
                    assertThat(it.errorCode.code).isEqualTo("IDEM002")
                    assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
                }
        }
    }

    @Test
    fun 멱등_선점_키가_없는_요청의_409는_오류_코드와_본문이_무엇이든_받은_예외를_그대로_던진다() {
        listOf(errorBody("INV009"), errorBody("INV004"), errorBody("C002"), "").forEach { body ->
            val conflict = clientError(HttpStatus.CONFLICT, body)
            doThrow(conflict).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }.describedAs("body=%s", body).isSameAs(conflict)
        }
    }

    @Test
    fun 해석하지_않는_실패는_받은_예외를_그대로_던진다() {
        listOf(
            clientError(HttpStatus.NOT_FOUND, errorBody("INV001")),
            HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "error", HttpHeaders.EMPTY, ByteArray(0), null),
            HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "error", HttpHeaders.EMPTY, ByteArray(0), null),
            ResourceAccessException("I/O error: Read timed out", SocketTimeoutException("Read timed out")),
            CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("inventory-command")),
            RuntimeException("배치 재고 예약 응답 없음")
        ).forEach { failure ->
            doThrow(failure).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }
                .describedAs("failure=%s", failure.javaClass.simpleName)
                .isSameAs(failure)
        }
    }

    private fun clientError(status: HttpStatus, body: String): HttpClientErrorException =
        HttpClientErrorException.create(
            status, status.reasonPhrase, HttpHeaders.EMPTY,
            body.toByteArray(StandardCharsets.UTF_8), StandardCharsets.UTF_8
        )

    private fun errorBody(code: String): String = """{"code":"$code","message":"오류","data":null}"""

    companion object {
        private val ITEMS = listOf(100L to 1)
    }
}
