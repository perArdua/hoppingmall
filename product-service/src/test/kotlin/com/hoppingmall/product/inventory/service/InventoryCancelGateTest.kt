package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.exception.InventoryBusyException
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("재고 취소 동시 실행 한도")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InventoryCancelGateTest {

    private val meterRegistry = SimpleMeterRegistry()
    private val executor = Executors.newCachedThreadPool()
    private val release = CountDownLatch(1)
    private val context = ApplicationContextRunner()
        .withBean(MeterRegistry::class.java, { meterRegistry })
        .withUserConfiguration(InventoryCancelGate::class.java)

    @AfterEach
    fun tearDown() {
        release.countDown()
        executor.shutdownNow()
    }

    @Test
    fun 한도만큼은_기다리지_않고_실행한다() {
        val gate = gate(permits = 2)
        hold(gate)

        assertThat(gate.withPermit { "done" }).isEqualTo("done")
        assertThat(waited()).isZero()
    }

    @Test
    fun 한도가_차면_앞의_실행이_끝날_때까지_기다렸다가_실행한다() {
        val gate = gate(permits = 1, waitMs = WAIT_LONG_MS)
        hold(gate)
        val waiting = executor.submit<String> { gate.withPermit { "done" } }
        awaitWaited(1)
        assertThat(waiting.isDone).isFalse()

        release.countDown()

        assertThat(waiting.get(10, TimeUnit.SECONDS)).isEqualTo("done")
        assertThat(rejected("queue_full") + rejected("wait_timeout")).isZero()
    }

    @Test
    fun 기다리는_시간을_넘기면_실행하지_않고_바쁨으로_거절한다() {
        val gate = gate(permits = 1, waitMs = 50)
        hold(gate)
        var ran = false

        assertThatThrownBy { gate.withPermit { ran = true } }.isInstanceOf(InventoryBusyException::class.java)

        assertThat(ran).isFalse()
        assertThat(waited()).isEqualTo(1.0)
        assertThat(rejected("wait_timeout")).isEqualTo(1.0)
        assertThat(rejected("queue_full")).isZero()
    }

    @Test
    fun 기다리는_수가_상한이면_기다리지_않고_바로_거절하고_자리가_나면_다시_받는다() {
        val gate = gate(permits = 1, waitMs = WAIT_LONG_MS, maxWaiting = 2)
        hold(gate)
        val waiting = (1..2).map { executor.submit<String> { gate.withPermit { "done" } } }
        awaitWaited(2)

        repeat(2) { assertThatThrownBy { gate.withPermit { } }.isInstanceOf(InventoryBusyException::class.java) }

        assertThat(rejected("queue_full")).isEqualTo(2.0)
        assertThat(waited()).isEqualTo(2.0)
        release.countDown()
        waiting.forEach { assertThat(it.get(10, TimeUnit.SECONDS)).isEqualTo("done") }
        assertThat(gate.withPermit { "after" }).isEqualTo("after")
    }

    @Test
    fun 자리가_나면_새로_온_취소보다_기다리던_취소를_먼저_실행한다() {
        val gate = gate(permits = 1, waitMs = WAIT_LONG_MS)

        repeat(OVERTAKING_ROUNDS) {
            val order = ConcurrentLinkedQueue<String>()
            val waiting = Thread { gate.withPermit { order += "waiting" } }.apply { isDaemon = true }
            gate.withPermit {
                waiting.start()
                awaitParked(waiting)
            }
            gate.withPermit { order += "late" }
            waiting.join(10_000)

            assertThat(order).containsExactly("waiting", "late")
        }
    }

    @Test
    fun 실행이_예외로_끝나도_자리를_돌려준다() {
        val gate = gate(permits = 1, waitMs = 50)

        repeat(3) {
            assertThatThrownBy { gate.withPermit { error("failed") } }.isInstanceOf(IllegalStateException::class.java)
        }

        assertThat(gate.withPermit { "done" }).isEqualTo("done")
    }

    @ParameterizedTest
    @CsvSource("0,1,1", "-1,1,1", "1,0,1", "1,-1,1", "1,1,0", "1,1,-1")
    fun 설정값이_1보다_작으면_생성할_수_없다(permits: Int, waitMs: Long, maxWaiting: Int) {
        assertThatThrownBy { InventoryCancelGate(meterRegistry, permits, waitMs, maxWaiting) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("inventory.cancel.")
    }

    @Test
    fun 설정이_없으면_네_건을_실행하고_백_건을_기다리게_한다() {
        context.withPropertyValues("inventory.cancel.wait-ms=$WAIT_LONG_MS").run { context ->
            val gate = context.getBean(InventoryCancelGate::class.java)
            repeat(4) { hold(gate) }
            assertThat(waited()).isZero()

            repeat(100) { executor.submit { gate.withPermit { } } }
            awaitWaited(100)
            assertThat(rejected("queue_full")).isZero()

            assertThatThrownBy { gate.withPermit { } }.isInstanceOf(InventoryBusyException::class.java)
            assertThat(rejected("queue_full")).isEqualTo(1.0)
        }
    }

    @Test
    fun 설정이_없으면_자리를_2초_기다린다() {
        context.withPropertyValues("inventory.cancel.permits=1").run { context ->
            val gate = context.getBean(InventoryCancelGate::class.java)
            hold(gate)
            val startedAt = System.nanoTime()

            assertThatThrownBy { gate.withPermit { } }.isInstanceOf(InventoryBusyException::class.java)

            assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isBetween(Duration.ofMillis(1_990), Duration.ofSeconds(6))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["inventory.cancel.permits", "inventory.cancel.wait-ms", "inventory.cancel.max-waiting"])
    fun 설정값이_0이면_기동하지_않는다(key: String) {
        context.withPropertyValues("$key=0").run { context ->
            assertThat(context.startupFailure).rootCause().hasMessageContaining(key)
        }
    }

    private fun gate(permits: Int, waitMs: Long = 1_000, maxWaiting: Int = 10) =
        InventoryCancelGate(meterRegistry, permits, waitMs, maxWaiting)

    private fun hold(gate: InventoryCancelGate): Future<*> {
        val held = CountDownLatch(1)
        val holder = executor.submit {
            gate.withPermit {
                held.countDown()
                release.await()
            }
        }
        assertThat(held.await(10, TimeUnit.SECONDS)).isTrue()
        return holder
    }

    private fun waited() = meterRegistry.counter("inventory.cancel.wait").count()

    private fun rejected(reason: String) = meterRegistry.counter("inventory.cancel.rejected", "reason", reason).count()

    private fun awaitWaited(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (waited() < count) {
            check(System.currentTimeMillis() < deadline) { "기다리는 취소가 ${count}건이 되지 않았다: ${waited()}" }
            Thread.onSpinWait()
        }
    }

    private fun awaitParked(thread: Thread) {
        val deadline = System.currentTimeMillis() + 10_000
        while (thread.state != Thread.State.TIMED_WAITING) {
            check(System.currentTimeMillis() < deadline) { "취소가 자리를 기다리지 않는다: ${thread.state}" }
            Thread.onSpinWait()
        }
    }

    companion object {
        private const val WAIT_LONG_MS = 30_000L
        private const val OVERTAKING_ROUNDS = 50
    }
}
