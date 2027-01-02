package com.hoppingmall.order.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.order.port.PaymentCancelAnswerServer
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.cancelled
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.failure
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.noPayment
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.notCancellable
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.outcome
import com.hoppingmall.order.port.PaymentCancelAnswerServer.Companion.pending
import com.hoppingmall.order.port.PaymentCancelPendingException
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentNotCancellableException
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
import org.slf4j.LoggerFactory
import java.time.Duration

@DisplayName("결제 취소를 gRPC로 보내는 어댑터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcPaymentCommandAdapterTest {

    private val payment = PaymentCancelAnswerServer()
    private val adapter = GrpcPaymentCommandAdapter(payment.stub)

    @AfterEach
    fun close() = payment.close()

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun 이번에_취소했거나_이미_취소된_결제라는_답이면_CANCELLED다(already: Boolean) {
        payment.answers(cancelled(already))

        assertThat(adapter.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.CANCELLED)
        assertThat(payment.received).containsExactly(ORDER_ID)
    }

    @Test
    fun 결제가_없다는_답이면_NOT_FOUND다() {
        payment.answers(noPayment())

        assertThat(adapter.cancelPayment(ORDER_ID)).isEqualTo(PaymentCancellationResult.NOT_FOUND)
        assertThat(payment.received).containsExactly(ORDER_ID)
    }

    @Test
    fun 진행_중이거나_취소할_수_없는_결제라는_답은_각각의_포트_예외로_던진다() {
        payment.answers(pending())
        assertThat(failureOfCancel()).isExactlyInstanceOf(PaymentCancelPendingException::class.java)

        payment.answers(notCancellable("FAILED"))
        assertThat(failureOfCancel()).isExactlyInstanceOf(PaymentNotCancellableException::class.java).hasMessageContaining("FAILED")
    }

    @Test
    fun 결과가_정해지지_않은_답은_취소도_결제_없음도_아니고_예외다() {
        payment.answers(outcome {})

        assertThat(failureOfCancel()).isExactlyInstanceOf(RuntimeException::class.java).hasMessageContaining("결제 취소 응답 없음")
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, mode = EnumSource.Mode.EXCLUDE, names = ["OK"])
    fun 상태로_온_실패는_NOT_FOUND라도_결제_없음으로_보지_않고_한_번만_보내고_그대로_던진다(code: Status.Code) {
        payment.answers(failure(code))

        assertThat(failureOfCancel()).isInstanceOfSatisfying(StatusRuntimeException::class.java) {
            assertThat(it.status.code).isEqualTo(code)
        }
    }

    @Test
    fun 부를_때마다_새_5초_기한을_준다() {
        payment.answers {
            Thread.sleep(600)
            cancelled()(it)
        }

        repeat(2) { adapter.cancelPayment(ORDER_ID) }

        assertThat(payment.timeLeft).hasSize(2).allSatisfy {
            assertThat(it).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(5))
        }
    }

    @Test
    fun 실패를_대신_답할_때는_스택_없이_이유만_한_줄로_남긴다() {
        val logger = LoggerFactory.getLogger(GrpcPaymentCommandAdapter::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)

        try {
            adapter.cancelPaymentFallback(ORDER_ID, PaymentNotCancellableException("REFUNDED"))
        } finally {
            logger.detachAppender(appender)
        }

        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage).contains("orderId=$ORDER_ID", "REFUNDED")
        assertThat(event.throwableProxy).isNull()
    }

    private fun failureOfCancel(): Throwable {
        val thrown = catchThrowable { adapter.cancelPayment(ORDER_ID) }
        assertThat(payment.received).containsExactly(ORDER_ID)
        return checkNotNull(thrown)
    }

    private companion object {
        const val ORDER_ID = 7L
    }
}
