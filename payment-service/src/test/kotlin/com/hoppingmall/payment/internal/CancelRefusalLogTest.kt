package com.hoppingmall.payment.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.payment.grpc.PaymentCommandServer
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.exception.PaymentCancelInProgressException
import com.hoppingmall.payment.payment.exception.PaymentInvalidStateException
import com.hoppingmall.payment.payment.exception.PaymentNotFoundException
import com.hoppingmall.payment.payment.service.PaymentCommandService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory

@DisplayName("결제 취소를 거절했을 때 두 전송 방식이 남기는 로그")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CancelRefusalLogTest {

    enum class Refusal(val exception: () -> RuntimeException) {
        GONE_BEFORE_LOCK({ PaymentNotFoundException() }),
        PENDING({ PaymentCancelInProgressException() }),
        NOT_CANCELLABLE({ PaymentInvalidStateException() }),
        INVALID_STATE({ IllegalStateException("상태 오류") })
    }

    private val paymentRepository: PaymentRepository = mock()
    private val paymentCommandService: PaymentCommandService = mock()
    private val server = PaymentCommandServer(paymentCommandService)
    private val http = HttpPaymentCommandCaller(paymentRepository, paymentCommandService)
    private val grpc = GrpcPaymentCommandCaller(server)
    private val appLogger = LoggerFactory.getLogger("com.hoppingmall") as Logger
    private val levelBefore: Level? = appLogger.level
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun recordLogs() {
        appLogger.level = Level.DEBUG
        appender.start()
        appLogger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        appLogger.detachAppender(appender)
        appLogger.level = levelBefore
        server.close()
    }

    @ParameterizedTest
    @EnumSource(Refusal::class)
    fun 거절은_두_방식_모두_WARN으로_한_번_남는다(refusal: Refusal) {
        cancelThrows(refusal.exception)

        assertThat(levelsWhile { http.cancelByOrder(ORDER_ID) }).containsExactly(Level.WARN)
        assertThat(levelsWhile { grpc.cancelByOrder(ORDER_ID) }).containsExactly(Level.WARN)
    }

    @Test
    fun 살아_있는_결제가_없는_것은_두_방식_모두_로그로_남기지_않는다() {
        whenever(paymentCommandService.findPaymentIdByOrderId(ORDER_ID)).thenReturn(null)

        assertThat(levelsWhile { http.cancelByOrder(ORDER_ID) }).isEmpty()
        assertThat(levelsWhile { grpc.cancelByOrder(ORDER_ID) }).isEmpty()
    }

    @Test
    fun 예상하지_못한_오류는_두_방식_모두_ERROR로_한_번_남는다() {
        cancelThrows { RuntimeException("고장") }

        assertThat(levelsWhile { http.cancelByOrder(ORDER_ID) }).containsExactly(Level.ERROR)
        assertThat(levelsWhile { grpc.cancelByOrder(ORDER_ID) }).containsExactly(Level.ERROR)
    }

    private fun cancelThrows(exception: () -> RuntimeException) {
        val payment = mock<Payment> { on { id }.thenReturn(PAYMENT_ID) }
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(payment)
        whenever(paymentCommandService.findPaymentIdByOrderId(ORDER_ID)).thenReturn(PAYMENT_ID)
        whenever(paymentCommandService.cancelPaymentInternal(any())).thenAnswer { throw exception() }
        whenever(paymentCommandService.cancelOrConfirmCancelled(any())).thenAnswer { throw exception() }
    }

    private fun levelsWhile(call: () -> CallerAnswer): List<Level> {
        appender.list.clear()
        call()
        return appender.list.map { it.level }
    }

    private companion object {
        const val ORDER_ID = 7001L
        const val PAYMENT_ID = 100L
    }
}
