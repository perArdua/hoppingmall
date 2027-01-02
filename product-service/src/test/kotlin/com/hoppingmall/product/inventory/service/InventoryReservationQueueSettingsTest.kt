package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.exception.InventoryBusyException
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration

@DisplayName("도착 순서 줄의 설정")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InventoryReservationQueueSettingsTest {

    private val meterRegistry = SimpleMeterRegistry()
    private val requestKeyReservation = mock<InventoryRequestKeyReservation> {
        on { answerWithoutPermit(any(), any()) } doReturn null
        on { answerAfterBusy(any(), any(), any()) } doAnswer { throw it.getArgument<RuntimeException>(2) }
    }
    private val context = ApplicationContextRunner()
        .withBean(MeterRegistry::class.java, { meterRegistry })
        .withBean(InventoryRequestKeyReservation::class.java, { requestKeyReservation })
        .withUserConfiguration(InventoryReservationGate::class.java, InventoryReservationQueue::class.java)

    @Test
    fun 설정이_없으면_차례를_2초_기다리고_기다린_시간을_결과마다_잰다() {
        context.withPropertyValues("inventory.semaphore.permits=1").run { context ->
            context.getBean(InventoryReservationGate::class.java).lineUp(mapOf(1L to 1))
            val startedAt = System.nanoTime()

            assertThatThrownBy { reserve(context.getBean(InventoryReservationQueue::class.java)) }
                .isInstanceOf(InventoryBusyException::class.java)

            assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(1_980), Duration.ofSeconds(6))
            assertThat(meterRegistry.get("inventory.reserve.queue.wait").tag("outcome", "timeout").timer().count()).isEqualTo(1)
        }
    }

    @Test
    fun 설정한_상한을_쓴다() {
        context.withPropertyValues(
            "inventory.semaphore.permits=1", "inventory.reserve.max-waiting=3", "inventory.reserve.max-waiting-per-product=2"
        ).run { context ->
            val gate = context.getBean(InventoryReservationGate::class.java)
            repeat(10) { runCatching { gate.lineUp(mapOf(1L to 1)) } }
            assertThat(gate.waiting()).isEqualTo(2)
            repeat(10) { runCatching { gate.lineUp(mapOf(2L to 1)) } }
            assertThat(gate.waiting()).isEqualTo(3)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["inventory.reserve.wait-ms", "inventory.reserve.max-waiting", "inventory.reserve.max-waiting-per-product"])
    fun 설정값이_0이면_기동하지_않는다(key: String) {
        context.withPropertyValues("$key=0").run { context ->
            assertThat(context.startupFailure).rootCause().hasMessageContaining(key)
        }
    }

    private fun reserve(queue: InventoryReservationQueue) =
        runBlocking { queue.inTurn(listOf(1L to 1), "key-1", deadlineMs = null) { emptyMap() } }
}
