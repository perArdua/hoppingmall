package com.hoppingmall.order.order.service

import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OpenStockConfirmation
import com.hoppingmall.order.order.domain.repository.SagaEventLogRepository
import com.hoppingmall.order.refund.exception.RefundPaymentProcessingExceptionHandler
import java.math.BigDecimal
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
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

    private val window = StockConfirmationWindow(sagaEventLogRepository, firstDelayMs = 10_000, retryMaxMs = 60_000, scanIntervalMs = 5_000)

    @ParameterizedTest
    @CsvSource("0, 1", "1, 1", "1000, 1", "1001, 2", "7500, 8", "8000, 7", "14000, 1", "14999, 1")
    fun 처음_다시_보내기_전에는_지금까지_기다린_만큼을_주되_다시_보낼_때를_넘기지_않는다(elapsedMs: Long, seconds: Long) {
        assertThat(retryAfter(elapsedMs)).isEqualTo(seconds)
    }

    @ParameterizedTest
    @CsvSource("15000, 15", "30000, 30", "60000, 60", "60001, 60", "86400000, 60")
    fun 차례가_지났는데_아직_보내지_못했으면_기다린_만큼을_주되_다시_보내는_가장_긴_간격을_넘기지_않는다(elapsedMs: Long, seconds: Long) {
        assertThat(retryAfter(elapsedMs)).isEqualTo(seconds)
    }

    @ParameterizedTest
    @CsvSource("600000, 20000, 25", "600000, 54999, 60", "600000, 60000, 60", "600000, -4999, 1", "12000, 20000, 12")
    fun 다시_보낼_시각이_정해져_있으면_그때까지를_준다(elapsedMs: Long, untilNextMs: Long, seconds: Long) {
        val now = openedAt.plus(Duration.ofMillis(elapsedMs))

        assertThat(window.retryAfterSeconds(openedAt, now.plus(Duration.ofMillis(untilNextMs)), now)).isEqualTo(seconds)
    }

    @Test
    fun 다른_인스턴스의_시계가_앞서_있어도_1초보다_작지_않다() {
        assertThat(retryAfter(-5_000)).isEqualTo(1)
    }

    @Test
    fun 기다리는_결제_완료가_없으면_대기_시간도_없다() {
        assertThat(window.retryAfterSecondsIfOpen(ORDER_ID)).isNull()
    }

    @Test
    fun 기다리는_주문은_예약한_상품이_있는_주문만_한_번에_묻는다() {
        whenever(sagaEventLogRepository.findOrderIdsWithOpenStockConfirmation(setOf(1L, 2L))).thenReturn(listOf(2L))

        val awaiting = window.orderIdsAwaitingConfirmation(listOf(item(1L, "a"), item(2L, "b"), item(2L, null), item(3L, null)))

        assertThat(awaiting).containsExactly(2L)
        verify(sagaEventLogRepository).findOrderIdsWithOpenStockConfirmation(setOf(1L, 2L))
    }

    @Test
    fun 예약한_상품이_없으면_묻지_않는다() {
        assertThat(window.orderIdsAwaitingConfirmation(listOf(item(3L, null)))).isEmpty()
        verifyNoInteractions(sagaEventLogRepository)
    }

    private fun item(orderId: Long, reservationId: String?) = OrderItem.create(
        orderId = orderId, sellerId = 5L, productId = 100L, productName = "상품",
        productPrice = BigDecimal("1000"), quantity = 1, reservationId = reservationId
    )

    @Test
    fun 설정이_없으면_다시_보내기와_같은_10초와_1분과_5초를_쓴다() {
        contextRunner().run { context ->
            val bean = context.getBean(StockConfirmationWindow::class.java)

            assertThat(bean.retryAfterSeconds(openedAt, null, openedAt.plusSeconds(9))).isEqualTo(6)
            assertThat(bean.retryAfterSeconds(openedAt, null, openedAt.plusSeconds(600))).isEqualTo(60)
        }
    }

    @Test
    fun 다시_보내기의_설정을_따른다() {
        contextRunner().withPropertyValues(
            "order.stock-confirmation.first-delay-ms=20000", "order.stock-confirmation.retry-max-ms=30000",
            "order.stock-confirmation.scan-interval-ms=1000"
        ).run { context ->
            val bean = context.getBean(StockConfirmationWindow::class.java)

            assertThat(bean.retryAfterSeconds(openedAt, null, openedAt.plusSeconds(18))).isEqualTo(3)
            assertThat(bean.retryAfterSeconds(openedAt, null, openedAt.plusSeconds(600))).isEqualTo(30)
        }
    }

    @Test
    fun 기다리는_결제_완료가_있으면_그_시각부터_센다() {
        val open = mock<OpenStockConfirmation> { on { createdAt } doReturn LocalDateTime.now().minusSeconds(20) }
        whenever(sagaEventLogRepository.findOpenStockConfirmation(ORDER_ID)).thenReturn(open)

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
        window.retryAfterSeconds(openedAt, null, openedAt.plus(Duration.ofMillis(elapsedMs)))

    private fun contextRunner() = ApplicationContextRunner()
        .withBean(SagaEventLogRepository::class.java, { sagaEventLogRepository })
        .withUserConfiguration(StockConfirmationWindow::class.java)

    companion object {
        private const val ORDER_ID = 10L
    }
}
