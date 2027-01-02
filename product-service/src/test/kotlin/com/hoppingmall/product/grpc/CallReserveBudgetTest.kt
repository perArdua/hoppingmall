package com.hoppingmall.product.grpc

import com.hoppingmall.product.inventory.exception.InventoryBudgetExceededException
import com.hoppingmall.product.inventory.exception.InventoryBusyException
import com.hoppingmall.product.inventory.service.ReserveDeadline
import io.grpc.Deadline
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

@DisplayName("호출의 기한에서 얻는 예약 예산")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CallReserveBudgetTest {

    @AfterEach
    fun clearDeadline() = ReserveDeadline.clear()

    @Test
    fun 예산은_호출의_기한보다_정확히_1초_먼저_끝나고_흐른_시간만큼_줄어든다() {
        val clock = FixedTicker()
        val deadline = Deadline.after(6_000, TimeUnit.MILLISECONDS, clock)

        assertThat(CallReserveBudget.endOf(deadline, now = NOW)).isEqualTo(NOW + 5_000)

        clock.advanceMillis(2_000)
        assertThat(CallReserveBudget.endOf(deadline, now = NOW + 2_000)).isEqualTo(NOW + 5_000)
    }

    @Test
    fun 남은_시간이_1초보다_짧으면_예산은_이미_끝나_있다() {
        val deadline = Deadline.after(999, TimeUnit.MILLISECONDS, FixedTicker())

        assertThat(CallReserveBudget.endOf(deadline, now = NOW)).isEqualTo(NOW - 1)
    }

    @Test
    fun 예산이_끝난_호출은_기한_없는_예약이_되지_않고_확인에_걸린다() {
        val spent = Deadline.after(500, TimeUnit.MILLISECONDS)

        assertThatThrownBy { ReserveDeadline.within(CallReserveBudget.endOf(spent)) { ReserveDeadline.check() } }
            .isInstanceOf(InventoryBudgetExceededException::class.java)
    }

    @Test
    fun 기한이_이미_지난_호출도_기한_없는_예약이_되지_않고_확인에_걸린다() {
        val expired = Deadline.after(-1, TimeUnit.MILLISECONDS)

        assertThat(expired.isExpired).isTrue()
        assertThatThrownBy { ReserveDeadline.within(CallReserveBudget.endOf(expired)) { ReserveDeadline.check() } }
            .isInstanceOf(InventoryBudgetExceededException::class.java)
    }

    @Test
    fun 일하는_동안에만_기한이_있고_예외로_끝나도_스레드에_남지_않는다() {
        val deadline = Deadline.after(6, TimeUnit.SECONDS)

        assertThat(ReserveDeadline.within(CallReserveBudget.endOf(deadline)) { ReserveDeadline.current() }).isNotNull()
        assertThat(ReserveDeadline.current()).isNull()

        assertThatThrownBy { ReserveDeadline.within(CallReserveBudget.endOf(deadline)) { throw InventoryBusyException() } }
            .isInstanceOf(InventoryBusyException::class.java)
        assertThat(ReserveDeadline.current()).isNull()
    }

    @Test
    fun 기한이_없는_호출에는_예산도_없다() {
        assertThat(ReserveDeadline.within(CallReserveBudget.ofCurrentCall()) { ReserveDeadline.current() }).isNull()
    }

    private class FixedTicker : Deadline.Ticker() {
        private var nanos = 0L

        fun advanceMillis(millis: Long) {
            nanos += TimeUnit.MILLISECONDS.toNanos(millis)
        }

        override fun nanoTime(): Long = nanos
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}
