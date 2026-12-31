package com.hoppingmall.order.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.order.grpc.OrderCommandServer
import com.hoppingmall.order.internal.InternalOrderCloseService.OrderClosing
import com.hoppingmall.order.order.exception.OrderInvalidStatusException
import com.hoppingmall.order.refund.exception.RefundNotCompletedException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory

@DisplayName("주문 닫기의 답마다 두 전송 방식이 남기는 로그")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CloseRefusalLogTest {

    enum class Answer(val levels: List<Level>, val close: () -> OrderClosing) {
        CLOSED(emptyList(), { OrderClosing.CLOSED }),
        NO_ORDER(emptyList(), { OrderClosing.NO_ORDER }),
        REFUND_INCOMPLETE(listOf(Level.WARN), { throw RefundNotCompletedException() }),
        NOT_CLOSABLE(listOf(Level.WARN), { throw OrderInvalidStatusException() }),
        INVALID_STATE(listOf(Level.WARN), { throw IllegalStateException("상태 오류") }),
        UNEXPECTED(listOf(Level.ERROR), { throw RuntimeException("고장") })
    }

    private val internalOrderCloseService: InternalOrderCloseService = mock()
    private val server = OrderCommandServer(internalOrderCloseService)
    private val callers = listOf(
        HttpOrderCommandCaller(InternalOrderController(internalOrderCloseService, mock())), GrpcOrderCommandCaller(server)
    )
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
    @EnumSource(Answer::class)
    fun 같은_답이면_두_방식이_같은_수준의_로그를_남긴다(answer: Answer) {
        whenever(internalOrderCloseService.close(any())).thenAnswer { answer.close() }

        assertThat(callers.map(::levelsWhileClosing)).containsOnly(answer.levels)
    }

    private fun levelsWhileClosing(caller: OrderCommandCaller): List<Level> {
        appender.list.clear()
        caller.close(7001L)
        return appender.list.map { it.level }
    }
}
