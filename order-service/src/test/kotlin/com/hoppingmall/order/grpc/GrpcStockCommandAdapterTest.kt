package com.hoppingmall.order.grpc

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.order.port.InventoryBusyException
import com.hoppingmall.order.port.InventoryRefusalStatus
import com.hoppingmall.order.port.InventoryRequestRefusedException
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsResponse
import com.hoppingmall.product.grpc.BatchCancelReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelReservationsResponse
import com.hoppingmall.product.grpc.BatchConfirmReservationsRequest
import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.IncreaseStockResponse
import io.grpc.Metadata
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

@DisplayName("재고 확정·취소·증가를 gRPC로 보내는 어댑터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcStockCommandAdapterTest {

    private val product = StockCommandServer()
    private val adapter = GrpcInventoryCommandAdapter(product.stub)

    enum class Command(val empty: Any, val send: GrpcInventoryCommandAdapter.() -> Any) {
        CONFIRM(BatchConfirmReservationsResponse.getDefaultInstance(), { confirmReservations(IDS) }),
        CANCEL(BatchCancelReservationsResponse.getDefaultInstance(), { cancelReservations(IDS) }),
        CANCEL_CONFIRMED(BatchCancelConfirmedReservationsResponse.getDefaultInstance(), { cancelConfirmedReservations(IDS) }),
        INCREASE(IncreaseStockResponse.getDefaultInstance(), { increaseStock(100L, 3, "order-1-item-10-restore") })
    }

    @AfterEach
    fun close() = product.close()

    @Test
    fun 확정함은_참으로_확정할_수_없음은_거짓으로_돌려준다() {
        product.answers(confirmation { confirmed = BatchConfirmReservationsResponse.Confirmed.getDefaultInstance() })
        assertThat(adapter.confirmReservations(IDS)).isTrue()

        product.answers(confirmation { notConfirmable = BatchConfirmReservationsResponse.NotConfirmable.getDefaultInstance() })
        assertThat(adapter.confirmReservations(IDS)).isFalse()

        assertThat(product.received).containsExactly(BatchConfirmReservationsRequest.newBuilder().addAllReservationIds(IDS).build())
    }

    @Test
    fun 두_취소는_예약_id를_그대로_보내고_끝남으로_답하면_조용히_끝난다() {
        product.answers(cancellation { done = BatchCancelReservationsResponse.Done.getDefaultInstance() })
        adapter.cancelReservations(IDS)
        assertThat(product.received).containsExactly(BatchCancelReservationsRequest.newBuilder().addAllReservationIds(IDS).build())

        product.answers(confirmedCancellation { done = BatchCancelConfirmedReservationsResponse.Done.getDefaultInstance() })
        adapter.cancelConfirmedReservations(IDS)
        assertThat(product.received)
            .containsExactly(BatchCancelConfirmedReservationsRequest.newBuilder().addAllReservationIds(IDS).build())
    }

    @Test
    fun 두_취소는_혼잡으로_답하면_혼잡_예외를_던진다() {
        product.answers(cancellation { busy = BatchCancelReservationsResponse.Busy.getDefaultInstance() })
        assertBusy(Command.CANCEL)

        product.answers(confirmedCancellation { busy = BatchCancelConfirmedReservationsResponse.Busy.getDefaultInstance() })
        assertBusy(Command.CANCEL_CONFIRMED)
    }

    @ParameterizedTest
    @EnumSource(Command::class, names = ["CONFIRM", "CANCEL", "CANCEL_CONFIRMED"])
    fun 종류가_정해지지_않은_답은_결과로_보지_않고_예외를_던진다(command: Command) {
        product.answers(command.empty)

        assertThat(failureOf(command)).isExactlyInstanceOf(RuntimeException::class.java).hasMessageContaining("응답 없음")
    }

    @Test
    fun 재고_증가는_상품과_수량과_요청_키를_그대로_보낸다() {
        product.answers(IncreaseStockResponse.getDefaultInstance())

        adapter.increaseStock(100L, 3, "order-1-item-10-restore")

        assertThat(product.received).containsExactly(
            IncreaseStockRequest.newBuilder().setProductId(100L).setQuantity(3).setRequestKey("order-1-item-10-restore").build()
        )
    }

    @ParameterizedTest
    @CsvSource(
        "INVALID_ARGUMENT, C001, INVALID_REQUEST",
        "INVALID_ARGUMENT, IRK001, INVALID_REQUEST",
        "NOT_FOUND, INV001, NOT_FOUND",
        "UNAUTHENTICATED, , UNTRUSTED_CALLER",
        "FAILED_PRECONDITION, INV004, CONFLICT",
        "INTERNAL, C002, CONFLICT",
        "INTERNAL, C003, CONFLICT"
    )
    fun 상태로_온_거절은_명령마다_상태와_오류_코드를_읽을_수_있는_포트_예외로_던진다(
        code: Status.Code,
        errorCode: String?,
        status: InventoryRefusalStatus
    ) {
        Command.entries.forEach { command ->
            product.answers(failure(code, errorCode))
            assertThat(failureOf(command)).isInstanceOfSatisfying(InventoryRequestRefusedException::class.java) {
                assertThat(it.status).isEqualTo(status)
                assertThat(it.errorCode).isEqualTo(errorCode)
            }
        }
    }

    @ParameterizedTest
    @CsvSource("UNAVAILABLE, ", "DEADLINE_EXCEEDED, ", "INTERNAL, S001", "UNKNOWN, ", "UNIMPLEMENTED, ")
    fun 거절이_아닌_실패는_명령마다_받은_상태를_그대로_던진다(code: Status.Code, errorCode: String?) {
        Command.entries.forEach { command ->
            product.answers(failure(code, errorCode))
            assertThat(failureOf(command)).isInstanceOfSatisfying(StatusRuntimeException::class.java) {
                assertThat(it.status.code).isEqualTo(code)
            }
        }
    }

    private fun assertBusy(command: Command) {
        assertThat(failureOf(command)).isInstanceOfSatisfying(InventoryBusyException::class.java) {
            assertThat(it.errorCode).isEqualTo("INV005")
        }
    }

    private fun failureOf(command: Command): Throwable {
        val thrown = catchThrowable { command.send(adapter) }
        assertThat(thrown).`as`("%s", command).isNotNull()
        assertThat(product.received).hasSize(1)
        return thrown
    }

    private fun confirmation(build: BatchConfirmReservationsResponse.Builder.() -> Unit) =
        BatchConfirmReservationsResponse.newBuilder().apply(build).build()

    private fun cancellation(build: BatchCancelReservationsResponse.Builder.() -> Unit) =
        BatchCancelReservationsResponse.newBuilder().apply(build).build()

    private fun confirmedCancellation(build: BatchCancelConfirmedReservationsResponse.Builder.() -> Unit) =
        BatchCancelConfirmedReservationsResponse.newBuilder().apply(build).build()

    private fun failure(code: Status.Code, errorCode: String?): StatusRuntimeException {
        val trailers = Metadata()
        if (errorCode != null) trailers.put(GrpcErrorTrailers.ERROR_CODE, errorCode)
        return code.toStatus().asRuntimeException(trailers)
    }

    private companion object {
        val IDS = listOf("rsv-1", "rsv-2")
    }
}
