package com.hoppingmall.order.order.service

import com.hoppingmall.order.metrics.StockRestorationMetrics
import com.hoppingmall.order.order.domain.StockRestoration
import com.hoppingmall.order.order.domain.repository.StockRestorationRepository
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.nio.channels.ClosedChannelException
import java.time.LocalDateTime

@ExtendWith(MockitoExtension::class)
@DisplayName("재고 복원 스케줄러 선점")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockRestorationSchedulerTest {

    @Mock
    private lateinit var stockRestorationRepository: StockRestorationRepository

    @Mock
    private lateinit var stockRestorationDelivery: StockRestorationDelivery

    @Mock
    private lateinit var stockRestorationMetrics: StockRestorationMetrics

    @Test
    fun 다른_인스턴스가_먼저_맡은_행은_보내지_않고_다음_행으로_넘어간다() {
        val taken = restoration(1L, FIRST_ORDER_ID)
        val free = restoration(2L, SECOND_ORDER_ID)
        whenever(stockRestorationRepository.findDue(any(), any())).thenReturn(listOf(taken, free))
        whenever(stockRestorationRepository.claim(eq(1L), any(), any())).thenReturn(0)
        whenever(stockRestorationRepository.claim(eq(2L), any(), any())).thenReturn(1)
        scheduler().deliverDue()

        verify(stockRestorationDelivery, never()).deliver(FIRST_ORDER_ID)
        verify(stockRestorationDelivery).deliver(SECOND_ORDER_ID)
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["UNAVAILABLE", "DEADLINE_EXCEEDED"])
    fun product의_답을_받지_못하면_그_주기를_끝내고_다음_행을_보내지_않는다(code: Status.Code) {
        givenTwoDue()
        whenever(stockRestorationDelivery.deliver(FIRST_ORDER_ID)).thenThrow(StatusRuntimeException(code.toStatus()))

        scheduler().deliverDue()

        verify(stockRestorationDelivery).deliver(FIRST_ORDER_ID)
        verify(stockRestorationDelivery, never()).deliver(SECOND_ORDER_ID)
        verify(stockRestorationRepository, never()).claim(eq(2L), any(), any())
    }

    @Test
    fun product로_보내는_순간_연결이_닫혀도_그_주기를_끝낸다() {
        givenTwoDue()
        whenever(stockRestorationDelivery.deliver(FIRST_ORDER_ID))
            .thenThrow(StatusRuntimeException(Status.UNKNOWN.withCause(ClosedChannelException())))

        scheduler().deliverDue()

        verify(stockRestorationDelivery, never()).deliver(SECOND_ORDER_ID)
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, names = ["INTERNAL", "UNIMPLEMENTED", "UNKNOWN"])
    fun product가_실패로_답하면_다음_행으로_넘어간다(code: Status.Code) {
        givenTwoDue()
        whenever(stockRestorationDelivery.deliver(FIRST_ORDER_ID)).thenThrow(StatusRuntimeException(code.toStatus()))

        scheduler().deliverDue()

        verify(stockRestorationDelivery).deliver(SECOND_ORDER_ID)
    }

    private fun givenTwoDue() {
        val due = listOf(restoration(1L, FIRST_ORDER_ID), restoration(2L, SECOND_ORDER_ID))
        whenever(stockRestorationRepository.findDue(any(), any())).thenReturn(due)
        whenever(stockRestorationRepository.claim(any(), any(), any())).thenReturn(1)
    }

    private fun scheduler() = StockRestorationScheduler(
        stockRestorationRepository, stockRestorationDelivery, stockRestorationMetrics,
        batchSize = 100, retryBaseMs = 10_000, retryMaxMs = 60_000, warnAfterAttempts = 5,
        retentionDays = 30, cleanupBatchSize = 1000
    )

    private fun restoration(restorationId: Long, orderId: Long): StockRestoration =
        StockRestoration(
            orderId = orderId,
            status = StockRestoration.PENDING,
            attempts = 0,
            nextAttemptAt = LocalDateTime.now(),
            createdAt = LocalDateTime.now()
        ).apply { id = restorationId }

    companion object {
        private const val FIRST_ORDER_ID = 11L
        private const val SECOND_ORDER_ID = 12L
    }
}
