package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.refund.exception.RefundPaymentProcessingExceptionHandler
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.env.StandardEnvironment
import java.time.Duration
import java.time.LocalDateTime

@DisplayName("재고 확정을 기다리는 주문에 알려 줄 대기 시간")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StockConfirmationWindowTest {

    private val openedAt = LocalDateTime.of(2026, 12, 28, 12, 0)

    private val sagaEventLogRepository: SagaEventLogRepository = mock()

    private val window = StockConfirmationWindow(sagaEventLogRepository, sagaTimeoutMs = 300_000, scanIntervalMs = 60_000)

    @ParameterizedTest
    @CsvSource(
        "0, 1", "1, 1", "1000, 1", "1001, 2", "2000, 2", "30000, 30",
        "179999, 180", "180000, 180", "181000, 179", "299999, 61", "300000, 60"
    )
    fun 시간_초과_전에는_지금까지_기다린_만큼을_주되_시간_초과_처리가_끝날_때를_넘기지_않는다(elapsedMs: Long, seconds: Long) {
        assertThat(retryAfter(elapsedMs)).isEqualTo(seconds)
    }

    @ParameterizedTest
    @CsvSource("300001, 60", "301000, 59", "358999, 2", "359000, 1", "359999, 1", "360000, 60", "360001, 60", "86400000, 60")
    fun 시간_초과_뒤에는_다음_검사까지의_시간을_주고_그것도_지나면_검사_간격을_준다(elapsedMs: Long, seconds: Long) {
        assertThat(retryAfter(elapsedMs)).isEqualTo(seconds)
    }

    @Test
    fun 다른_인스턴스의_시계가_앞서_있어도_1초보다_작지_않다() {
        assertThat(retryAfter(-5_000)).isEqualTo(1)
    }

    @Test
    fun 검사_간격이_1초보다_짧아도_0을_주지_않는다() {
        val fast = StockConfirmationWindow(sagaEventLogRepository, sagaTimeoutMs = 100, scanIntervalMs = 0)

        assertThat(fast.retryAfterSeconds(openedAt, openedAt.plusSeconds(10))).isEqualTo(1)
    }

    @Test
    fun 기다리는_결제_완료가_없으면_대기_시간도_없다() {
        assertThat(window.retryAfterSecondsIfOpen(ORDER_ID)).isNull()
    }

    @Test
    fun 설정이_없으면_시간_초과_스케줄러와_같은_5분과_1분을_쓴다() {
        contextRunner().run { context ->
            val bean = context.getBean(StockConfirmationWindow::class.java)

            assertThat(bean.retryAfterSeconds(openedAt, openedAt.plusSeconds(299))).isEqualTo(61)
            assertThat(bean.retryAfterSeconds(openedAt, openedAt.plusSeconds(600))).isEqualTo(60)
        }
    }

    @Test
    fun 시간_초과_스케줄러의_설정을_따른다() {
        contextRunner().withPropertyValues("saga.timeout-ms=10000", "saga.timeout-scan-interval-ms=4000").run { context ->
            val bean = context.getBean(StockConfirmationWindow::class.java)

            assertThat(bean.retryAfterSeconds(openedAt, openedAt.plusSeconds(9))).isEqualTo(5)
            assertThat(bean.retryAfterSeconds(openedAt, openedAt.plusSeconds(14))).isEqualTo(4)
        }
    }

    @Test
    fun 기다리는_결제_완료가_있으면_그_시각부터_센다() {
        whenever(sagaEventLogRepository.findOpenPaymentCompletedAt(ORDER_ID)).thenReturn(LocalDateTime.now().minusSeconds(20))

        assertThat(window.retryAfterSecondsIfOpen(ORDER_ID)).isBetween(20L, 40L)
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 프로필과_상관없이_환불_거절에_쓰는_빈을_등록한다(profile: String) {
        val environment = StandardEnvironment().apply { setActiveProfiles(profile) }
        val candidates = ClassPathScanningCandidateComponentProvider(true, environment)
            .findCandidateComponents("com.hoppingmall.order")
            .map { it.beanClassName }

        assertThat(candidates).contains(
            StockConfirmationWindow::class.java.name,
            RefundPaymentProcessingExceptionHandler::class.java.name
        )
    }

    private fun retryAfter(elapsedMs: Long): Long =
        window.retryAfterSeconds(openedAt, openedAt.plus(Duration.ofMillis(elapsedMs)))

    private fun contextRunner() = ApplicationContextRunner()
        .withBean(SagaEventLogRepository::class.java, { sagaEventLogRepository })
        .withUserConfiguration(StockConfirmationWindow::class.java)

    companion object {
        private const val ORDER_ID = 10L
    }
}
