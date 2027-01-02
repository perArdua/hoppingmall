package com.hoppingmall.payment.grpc

import com.hoppingmall.order.grpc.OrderCommandServiceGrpc
import com.hoppingmall.payment.port.CloseAnswer
import com.hoppingmall.payment.port.OrderCloseAnswerServer
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.closed
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.failure
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.noOrder
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.notClosable
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.outcome
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.refundIncomplete
import com.hoppingmall.payment.port.OrderNotClosableException
import com.hoppingmall.payment.port.OrderRefundIncompleteException
import com.hoppingmall.payment.port.OrderToCloseNotFoundException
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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.nio.channels.ClosedChannelException
import java.time.Duration

@DisplayName("주문 닫기를 gRPC로 보내는 어댑터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcOrderCommandAdapterTest {

    private val order = OrderCloseAnswerServer()
    private val adapter = GrpcOrderCommandAdapter(order.stub)

    enum class Refusal(val answer: CloseAnswer, val exception: Class<out Throwable>, val told: String) {
        NO_ORDER(noOrder(), OrderToCloseNotFoundException::class.java, "orderId=7"),
        REFUND_INCOMPLETE(refundIncomplete(), OrderRefundIncompleteException::class.java, "RFD014"),
        NOT_CLOSABLE(notClosable("CANCEL_FAILED"), OrderNotClosableException::class.java, "status=CANCEL_FAILED")
    }

    @AfterEach
    fun close() = order.close()

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun 이번에_닫았거나_이미_닫힌_주문이라는_답이면_true다(already: Boolean) {
        order.answers(closed(already))

        assertThat(adapter.cancelOrder(ORDER_ID)).isTrue()
        assertThat(order.received.map { it.targetId }).containsExactly(ORDER_ID)
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 닫지_않았다는_답은_이유가_담긴_포트_예외로_던진다(refusal: Refusal) {
        order.answers(refusal.answer)

        assertThat(failureOfClose()).isExactlyInstanceOf(refusal.exception).hasMessageContaining(refusal.told)
    }

    @Test
    fun 결과가_정해지지_않은_답은_닫힘이_아니고_예외다() {
        order.answers(outcome {})

        assertThat(failureOfClose()).isExactlyInstanceOf(RuntimeException::class.java).hasMessageContaining("주문 닫기 응답 없음")
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, mode = EnumSource.Mode.EXCLUDE, names = ["OK"])
    fun 상태로_온_실패는_NOT_FOUND라도_한_번만_보내고_그대로_던진다(code: Status.Code) {
        order.answers(failure(code))

        assertThat(failureOfClose()).isInstanceOfSatisfying(StatusRuntimeException::class.java) {
            assertThat(it.status.code).isEqualTo(code)
        }
    }

    @Test
    fun 보내는_순간_연결이_닫혀도_다시_보내지_않고_던진다() {
        val closed = StatusRuntimeException(Status.UNKNOWN.withCause(ClosedChannelException()))
        val stub = mock<OrderCommandServiceGrpc.OrderCommandServiceBlockingStub>()
        whenever(stub.withDeadlineAfter(any(), any())).thenReturn(stub)
        whenever(stub.closeOrder(any())).thenThrow(closed)

        assertThat(catchThrowable { GrpcOrderCommandAdapter(stub).cancelOrder(ORDER_ID) }).isSameAs(closed)

        verify(stub, times(1)).closeOrder(any())
    }

    @Test
    fun 부를_때마다_새_5초_기한을_준다() {
        adapter.cancelOrder(ORDER_ID)
        order.answers {
            Thread.sleep(600)
            closed()(it)
        }

        repeat(2) { adapter.cancelOrder(ORDER_ID) }

        assertThat(order.timeLeft).hasSize(2).allSatisfy {
            assertThat(it).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(5))
        }
    }

    private fun failureOfClose(): Throwable {
        val thrown = catchThrowable { adapter.cancelOrder(ORDER_ID) }
        assertThat(order.received.map { it.targetId }).containsExactly(ORDER_ID)
        return checkNotNull(thrown)
    }

    private companion object {
        const val ORDER_ID = 7L
    }
}
