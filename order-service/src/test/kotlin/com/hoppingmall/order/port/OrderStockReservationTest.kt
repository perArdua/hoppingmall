package com.hoppingmall.order.port

import com.hoppingmall.idempotency.IdempotencyConflictException
import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.grpc.Status
import io.grpc.StatusRuntimeException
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
import org.springframework.http.HttpStatus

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
    fun 재고_부족은_409_ORD007_재고_부족으로_바꾼다() {
        doThrow(InventorySoldOutException()).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

        assertThatThrownBy { reservation.reserveStock(ITEMS) }
            .isInstanceOfSatisfying(OrderOutOfStockException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("ORD007")
                assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            }
    }

    @Test
    fun 재고_부족이_아니거나_오류_코드가_없는_잘못된_요청은_받은_예외를_그대로_던진다() {
        listOf("INV007", "C001", null).forEach { code ->
            val badRequest = InventoryRequestRefusedException(InventoryRefusalStatus.INVALID_REQUEST, code)
            doThrow(badRequest).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }.describedAs("code=%s", code).isSameAs(badRequest)
        }
    }

    @Test
    fun 혼잡과_예산_초과는_ORD008_주문_혼잡으로_바꾼다() {
        listOf("INV005", "INV006", null).forEach { code ->
            doThrow(InventoryBusyException(code)).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }
                .describedAs("code=%s", code)
                .isInstanceOfSatisfying(OrderBusyException::class.java) {
                    assertThat(it.errorCode.code).isEqualTo("ORD008")
                    assertThat(it.errorCode.status).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                }
        }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_요청_키_충돌은_IDEM002_멱등_충돌로_바꾼다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        doThrow(ReservationKeyConflictException()).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

        assertThatThrownBy { reservation.reserveStock(ITEMS) }
            .isInstanceOfSatisfying(IdempotencyConflictException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("IDEM002")
                assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            }
    }

    @Test
    fun 멱등_선점_키가_있는_요청의_저장_충돌은_오류_코드가_무엇이든_IDEM002_멱등_충돌로_바꾼다() {
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        listOf("INV004", "C002", "C003", null).forEach { code ->
            doThrow(conflict(code)).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }
                .describedAs("code=%s", code)
                .isInstanceOfSatisfying(IdempotencyConflictException::class.java) {
                    assertThat(it.errorCode.code).isEqualTo("IDEM002")
                    assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
                }
        }
    }

    @Test
    fun 멱등_선점_키가_없는_요청의_충돌은_오류_코드가_무엇이든_받은_예외를_그대로_던진다() {
        listOf(ReservationKeyConflictException(), conflict("INV004"), conflict("C002"), conflict("C003"), conflict(null)).forEach { conflict ->
            doThrow(conflict).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }.describedAs("conflict=%s", conflict).isSameAs(conflict)
        }
    }

    @Test
    fun 해석하지_않는_실패는_받은_예외를_그대로_던진다() {
        listOf(
            InventoryRequestRefusedException(InventoryRefusalStatus.NOT_FOUND, "INV001"),
            InventoryRequestRefusedException(InventoryRefusalStatus.UNTRUSTED_CALLER, null),
            StatusRuntimeException(Status.INTERNAL),
            StatusRuntimeException(Status.UNAVAILABLE),
            StatusRuntimeException(Status.DEADLINE_EXCEEDED),
            CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("inventory-command")),
            RuntimeException("배치 재고 예약 응답 없음")
        ).forEach { failure ->
            doThrow(failure).whenever(inventoryCommandPort).batchReserveStock(ITEMS)

            assertThatThrownBy { reservation.reserveStock(ITEMS) }
                .describedAs("failure=%s", failure.javaClass.simpleName)
                .isSameAs(failure)
        }
    }

    private fun conflict(code: String?) = InventoryRequestRefusedException(InventoryRefusalStatus.CONFLICT, code)

    companion object {
        private val ITEMS = listOf(100L to 1)
    }
}
