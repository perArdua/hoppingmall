package com.hoppingmall.order.grpc

import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.port.HttpInventoryCommandAdapter
import com.hoppingmall.order.port.InventoryBusyException
import com.hoppingmall.order.port.InventoryRefusalStatus
import com.hoppingmall.order.port.InventoryRequestRefusedException
import com.hoppingmall.order.port.InventorySoldOutException
import com.hoppingmall.order.port.ReservationKeyConflictException
import com.hoppingmall.order.port.ReserveAnswerServer
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.budgetExceeded
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.busy
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.failure
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.keyConflict
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.outcome
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.reserved
import com.hoppingmall.order.port.ReserveAnswerServer.Companion.soldOut
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import java.time.Duration

@DisplayName("재고 예약을 gRPC로 보내는 어댑터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcInventoryCommandAdapterTest {

    private val product = ReserveAnswerServer()
    private val httpAdapter = mock<HttpInventoryCommandAdapter>()
    private val adapter = GrpcInventoryCommandAdapter(product.stub, httpAdapter)

    @AfterEach
    fun close() {
        IdempotencyRequestContext.clear()
        product.close()
    }

    @Test
    fun 상품과_수량을_보내고_상품마다_예약_id를_돌려주며_HTTP로는_보내지_않는다() {
        product.answers(reserved(100L to "rsv-1", 200L to "rsv-2"))

        assertThat(adapter.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1", 200L to "rsv-2"))

        assertThat(product.received.single().itemsList.map { it.productId to it.quantity }).isEqualTo(ITEMS)
        verifyNoInteractions(httpAdapter)
    }

    @Test
    fun 예약_id가_빠진_상품이_있어도_받은_예약_id만_그대로_돌려준다() {
        product.answers(reserved(100L to "rsv-1"))

        assertThat(adapter.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))
    }

    @Test
    fun 구매자의_요청이_열려_있으면_선점_키를_없으면_부를_때마다_새_키를_요청_키로_보낸다() {
        product.answers(reserved())

        repeat(2) { adapter.batchReserveStock(ITEMS) }
        IdempotencyRequestContext.open(PendingIdempotency("claim-key", "POST", "/api/v1/orders", "fp", 24L))
        adapter.batchReserveStock(ITEMS)

        val keys = product.received.map { it.requestKey }
        assertThat(keys.take(2)).doesNotHaveDuplicates().allMatch { it.isNotBlank() }
        assertThat(keys.last()).isEqualTo("claim-key")
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["UNAVAILABLE", "DEADLINE_EXCEEDED"])
    fun 답을_받지_못하면_같은_요청을_새_6초로_한_번만_더_보낸다(code: Status.Code) {
        product.answers({ Thread.sleep(700); failure(code)(it) }, reserved(100L to "rsv-1"))

        assertThat(adapter.batchReserveStock(ITEMS)).isEqualTo(mapOf(100L to "rsv-1"))

        assertThat(product.received).hasSize(2)
        assertThat(product.received[1]).isEqualTo(product.received[0])
        assertThat(product.timeLeft).hasSize(2).allSatisfy { assertThat(it).isBetween(Duration.ofMillis(5_400), Duration.ofSeconds(6)) }
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["UNAVAILABLE", "DEADLINE_EXCEEDED"])
    fun 다시_보내도_답을_받지_못하면_두_번에서_멈추고_받은_상태를_던진다(code: Status.Code) {
        product.answers(failure(code))

        val thrown = catchThrowable { adapter.batchReserveStock(ITEMS) }

        assertThat((thrown as StatusRuntimeException).status.code).isEqualTo(code)
        assertThat(product.received).hasSize(2)
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, mode = EnumSource.Mode.EXCLUDE, names = ["OK", "UNAVAILABLE", "DEADLINE_EXCEEDED"])
    fun 그_밖의_실패는_다시_보내지_않는다(code: Status.Code) {
        product.answers(failure(code))

        assertThat(catchThrowable { adapter.batchReserveStock(ITEMS) }).isNotNull()

        assertThat(product.received).hasSize(1)
    }

    @Test
    fun 답의_종류마다_정해진_포트_예외를_한_번_보내고_던진다() {
        product.answers(soldOut())
        assertThat(refusal()).isExactlyInstanceOf(InventorySoldOutException::class.java)
        product.answers(busy())
        assertThat(refusal()).isInstanceOfSatisfying(InventoryBusyException::class.java) { assertThat(it.errorCode).isEqualTo("INV005") }
        product.answers(budgetExceeded())
        assertThat(refusal()).isInstanceOfSatisfying(InventoryBusyException::class.java) { assertThat(it.errorCode).isEqualTo("INV006") }
        product.answers(keyConflict())
        assertThat(refusal()).isExactlyInstanceOf(ReservationKeyConflictException::class.java)
    }

    @Test
    fun 종류가_정해지지_않은_답은_성공으로_보지_않고_예외를_던진다() {
        product.answers(outcome {})

        assertThat(refusal()).isExactlyInstanceOf(RuntimeException::class.java).hasMessageContaining("배치 재고 예약 응답 없음")
    }

    @ParameterizedTest
    @CsvSource(
        "INVALID_ARGUMENT, INV007, INVALID_REQUEST",
        "INVALID_ARGUMENT, INV010, INVALID_REQUEST",
        "INVALID_ARGUMENT, C001, INVALID_REQUEST",
        "INVALID_ARGUMENT, , INVALID_REQUEST",
        "NOT_FOUND, INV001, NOT_FOUND",
        "UNAUTHENTICATED, , UNTRUSTED_CALLER",
        "FAILED_PRECONDITION, INV004, CONFLICT",
        "INTERNAL, C002, CONFLICT",
        "INTERNAL, C003, CONFLICT"
    )
    fun 상태로_온_거절은_상태와_오류_코드를_읽을_수_있는_포트_예외로_던진다(code: Status.Code, errorCode: String?, status: InventoryRefusalStatus) {
        product.answers(failure(code, errorCode))

        assertThat(refusal()).isInstanceOfSatisfying(InventoryRequestRefusedException::class.java) {
            assertThat(it.status).isEqualTo(status)
            assertThat(it.errorCode).isEqualTo(errorCode)
        }
    }

    @Test
    fun 다른_업무_거절로_온_혼잡도_혼잡으로_본다() {
        product.answers(failure(Status.Code.ABORTED, "INV005"))

        assertThat(refusal()).isInstanceOfSatisfying(InventoryBusyException::class.java) { assertThat(it.errorCode).isEqualTo("INV005") }
    }

    @ParameterizedTest
    @CsvSource("INTERNAL, S001", "INTERNAL, ", "UNKNOWN, ", "UNIMPLEMENTED, ", "PERMISSION_DENIED, ")
    fun 거절이_아닌_실패는_받은_상태를_그대로_던진다(code: Status.Code, errorCode: String?) {
        product.answers(failure(code, errorCode))

        assertThat(refusal()).isInstanceOfSatisfying(StatusRuntimeException::class.java) { assertThat(it.status.code).isEqualTo(code) }
    }

    @Test
    fun 예약이_아닌_명령은_받은_값_그대로_HTTP_어댑터에_한_번씩_넘긴다() {
        val http = mock<HttpInventoryCommandAdapter> {
            on { reserveStock(1L, 2) } doReturn "rsv-1"
            on { confirmReservations(listOf("rsv-1")) } doReturn true
        }
        val adapter = GrpcInventoryCommandAdapter(product.stub, http)

        adapter.decreaseStock(1L, 2)
        adapter.increaseStock(1L, 3, "key-1")
        assertThat(adapter.reserveStock(1L, 2)).isEqualTo("rsv-1")
        assertThat(adapter.confirmReservations(listOf("rsv-1"))).isTrue()
        adapter.cancelReservations(listOf("rsv-2"))
        adapter.cancelConfirmedReservations(listOf("rsv-3"))

        verify(http).decreaseStock(1L, 2)
        verify(http).increaseStock(1L, 3, "key-1")
        verify(http).reserveStock(1L, 2)
        verify(http).confirmReservations(listOf("rsv-1"))
        verify(http).cancelReservations(listOf("rsv-2"))
        verify(http).cancelConfirmedReservations(listOf("rsv-3"))
        verifyNoMoreInteractions(http)
        assertThat(product.received).isEmpty()
    }

    private fun refusal(): Throwable {
        val thrown = catchThrowable { adapter.batchReserveStock(ITEMS) }
        assertThat(product.received).hasSize(1)
        assertThat(thrown).isNotNull().isNotInstanceOfAny(IllegalStateException::class.java, IllegalArgumentException::class.java)
        return thrown
    }

    private companion object {
        val ITEMS = listOf(100L to 2, 200L to 3)
    }
}
