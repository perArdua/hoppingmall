package com.hoppingmall.product.internal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.product.grpc.GrpcInventoryCommandService
import com.hoppingmall.product.grpc.InventoryCommandRejections
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import com.hoppingmall.product.grpc.reservationQueue
import com.hoppingmall.product.internal.InventoryCommandEntryContract.Refusal
import com.hoppingmall.product.internal.service.AppliedRequestKeyGuard
import com.hoppingmall.product.inventory.service.InventoryCommandService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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

@DisplayName("예약을 거절했을 때 두 전송 방식이 남기는 로그")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ReserveRefusalLogTest {

    private val inventoryCommandService: InventoryCommandService = mock()
    private val guard: AppliedRequestKeyGuard = mock()
    private val server = InventoryCommandTestServer(
        GrpcInventoryCommandService(inventoryCommandService, reservationQueue(), mock(), guard, InventoryCommandRejections(SimpleMeterRegistry()))
    )
    private val http = HttpInventoryCommandCaller(inventoryCommandService, guard)
    private val grpc = GrpcInventoryCommandCaller(server)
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
    fun 거절의_로그는_수와_수준이_HTTP와_같고_ERROR가_없다(refusal: Refusal) {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw refusal.exception() }

        val overHttp = levelsWhile { http.reserve(ITEMS, "key-1") }
        val overGrpc = levelsWhile { grpc.reserve(ITEMS, "key-1") }

        assertThat(overGrpc).isEqualTo(overHttp)
        assertThat(overGrpc).containsExactly(if (refusal == Refusal.BUSY) Level.DEBUG else Level.WARN)
    }

    @Test
    fun 예상하지_못한_오류는_두_방식_모두_ERROR로_한_번_남는다() {
        whenever(inventoryCommandService.batchReserveStock(any(), any())).thenAnswer { throw RuntimeException("고장") }

        assertThat(levelsWhile { http.reserve(ITEMS, "key-1") }).containsExactly(Level.ERROR)
        assertThat(levelsWhile { grpc.reserve(ITEMS, "key-1") }).containsExactly(Level.ERROR)
    }

    private fun levelsWhile(call: () -> CallerAnswer): List<Level> {
        appender.list.clear()
        call()
        return appender.list.map { it.level }
    }

    private companion object {
        val ITEMS = listOf(1L to 1)
    }
}
