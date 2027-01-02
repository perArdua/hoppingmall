package com.hoppingmall.payment.payment.service

import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.coupon.domain.repository.UserCouponRepository
import com.hoppingmall.payment.coupon.service.CouponCommandServiceImpl
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.dto.PaymentResult
import com.hoppingmall.payment.payment.dto.request.PaymentRequest
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.point.domain.Point
import com.hoppingmall.payment.point.domain.PointHistoryRepository
import com.hoppingmall.payment.point.domain.PointRepository
import com.hoppingmall.payment.point.service.PointCommandServiceImpl
import com.hoppingmall.payment.point.service.PointDomainService
import com.hoppingmall.payment.point.service.strategy.PointEarnRateStrategy
import com.hoppingmall.payment.support.FakeOrderSummaryQueryPort
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("오래된 진행 중 결제 닫기 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StalePendingPaymentMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var pointRepository: PointRepository

    @Autowired
    private lateinit var pointHistoryRepository: PointHistoryRepository

    @Autowired
    private lateinit var userCouponRepository: UserCouponRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val orderSummaryQueryPort = FakeOrderSummaryQueryPort()
    private val gateway = mock<PaymentService>()
    private val eventPublisher = mock<TransactionalEventPublisher>()
    private val notificationService = mock<PaymentNotificationService>()
    private val pointEarnRateStrategy = mock<PointEarnRateStrategy>()

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM point_histories")
        jdbcTemplate.update("DELETE FROM points")
        jdbcTemplate.update("DELETE FROM payments")
        orderSummaryQueryPort.put(ORDER_ID, BUYER_ID, ORDER_TOTAL)
        pointRepository.saveAndFlush(Point(userId = BUYER_ID, balance = BigDecimal("10000")))
        whenever(pointEarnRateStrategy.getEarnRate(any())).thenReturn(BigDecimal("0.01"))
        whenever(gateway.processPayment(any())).thenAnswer { PaymentResult.success(it.arguments[0] as Payment, TRANSACTION_ID) }
    }

    @Test
    fun 결제사가_모르는_오래된_결제는_실패로_닫히고_쿠폰과_포인트가_돌아와_같은_주문을_다시_결제할_수_있다() {
        givenStoppedPayment()
        givenUsedCoupon()

        scheduler().closeStalePendingPayments()
        scheduler().closeStalePendingPayments()

        assertThat(statuses()).containsExactly("FAILED")
        assertThat(balance()).isEqualByComparingTo("10000")
        assertThat(histories()).containsExactly("USE:-3000.00", "REFUND:3000.00")
        assertThat(couponStatus()).isEqualTo("ISSUED")
        verify(notificationService, times(1)).publishPaymentFailedNotification(any())
        assertThat(service().processPayment(request(), BUYER_ID).status).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(statuses()).containsExactly("FAILED", "SUCCESS")
    }

    @Test
    fun 기준_시간이_지나지_않은_진행_중_결제는_그대로_둔다() {
        givenStoppedPayment()
        jdbcTemplate.update("UPDATE payments SET created_at = created_at + INTERVAL 7 MINUTE")

        scheduler().closeStalePendingPayments()

        assertThat(statuses()).containsExactly("PENDING")
        assertThat(balance()).isEqualByComparingTo("7000")
        verify(gateway, never()).findResult(any())
    }

    @Test
    fun 결제사가_성공했다고_답하면_성공으로_저장하고_완료_이벤트를_한_번_낸다() {
        givenStoppedPayment()
        whenever(gateway.findResult(any())).thenAnswer { PaymentResult.success(it.arguments[0] as Payment, TRANSACTION_ID) }

        scheduler().closeStalePendingPayments()
        scheduler().closeStalePendingPayments()

        assertThat(statuses()).containsExactly("SUCCESS")
        assertThat(balance()).isEqualByComparingTo("7000")
        verifyCompletedEvents(1)
    }

    @Test
    fun 두_인스턴스가_같은_결제를_동시에_닫아도_포인트와_알림은_한_번이다() {
        givenStoppedPayment()
        val firstHoldsRow = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        doAnswer {
            firstHoldsRow.countDown()
            releaseFirst.await(30, TimeUnit.SECONDS)
            null
        }.whenever(notificationService).publishPaymentFailedNotification(any())

        val first = executor.submit { scheduler().closeStalePendingPayments() }
        assertThat(firstHoldsRow.await(20, TimeUnit.SECONDS)).isTrue()
        val enteredAt = AtomicLong()
        val second = executor.submit {
            enteredAt.set(System.currentTimeMillis())
            scheduler().closeStalePendingPayments()
        }
        awaitLockWait(second, enteredAt, "두 번째 인스턴스의 닫기", "payments")
        releaseFirst.countDown()
        first.get(30, TimeUnit.SECONDS)
        second.get(30, TimeUnit.SECONDS)

        assertThat(statuses()).containsExactly("FAILED")
        assertThat(balance()).isEqualByComparingTo("10000")
        assertThat(histories()).containsExactly("USE:-3000.00", "REFUND:3000.00")
        verify(notificationService, times(1)).publishPaymentFailedNotification(any())
    }

    @Test
    fun 결제사_응답을_기다리는_동안_실패로_닫히면_늦은_성공은_결제사에서_취소되고_다른_것은_그대로다() {
        val askedGateway = CountDownLatch(1)
        val answer = CountDownLatch(1)
        whenever(gateway.processPayment(any())).thenAnswer {
            askedGateway.countDown()
            answer.await(30, TimeUnit.SECONDS)
            PaymentResult.success(it.arguments[0] as Payment, TRANSACTION_ID)
        }

        val paying = executor.submit(Callable { service().processPayment(request(POINTS), BUYER_ID) })
        assertThat(askedGateway.await(20, TimeUnit.SECONDS)).isTrue()
        makeOld()
        scheduler().closeStalePendingPayments()
        answer.countDown()
        val response = paying.get(30, TimeUnit.SECONDS)

        assertThat(response.status).isEqualTo(PaymentStatus.FAILED)
        assertThat(statuses()).containsExactly("FAILED")
        assertThat(balance()).isEqualByComparingTo("10000")
        assertThat(histories()).containsExactly("USE:-3000.00", "REFUND:3000.00")
        verify(gateway, times(1)).cancel(any(), eq(TRANSACTION_ID))
        verifyCompletedEvents(0)
    }

    @Test
    fun 성공을_저장하는_중인_결제를_닫으려_하면_기다렸다가_성공을_그대로_둔다() {
        val saving = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val earnRateAsked = CountDownLatch(1)
        val answerEarnRate = CountDownLatch(1)
        whenever(pointEarnRateStrategy.getEarnRate(any())).thenAnswer {
            earnRateAsked.countDown()
            answerEarnRate.await(30, TimeUnit.SECONDS)
            BigDecimal("0.01")
        }
        doAnswer {
            saving.countDown()
            commit.await(30, TimeUnit.SECONDS)
            null
        }.whenever(notificationService).publishPaymentCompletedNotification(any())

        val paying = executor.submit(Callable { service().processPayment(request(POINTS), BUYER_ID) })
        assertThat(earnRateAsked.await(20, TimeUnit.SECONDS)).isTrue()
        makeOld()
        answerEarnRate.countDown()
        assertThat(saving.await(20, TimeUnit.SECONDS)).isTrue()
        val enteredAt = AtomicLong()
        val closing = executor.submit {
            enteredAt.set(System.currentTimeMillis())
            scheduler().closeStalePendingPayments()
        }
        awaitLockWait(closing, enteredAt, "오래된 결제 닫기", "payments")
        commit.countDown()
        closing.get(30, TimeUnit.SECONDS)

        assertThat(paying.get(30, TimeUnit.SECONDS).status).isEqualTo(PaymentStatus.SUCCESS)
        assertThat(statuses()).containsExactly("SUCCESS")
        assertThat(balance()).isEqualByComparingTo("7000")
        assertThat(histories()).containsExactly("USE:-3000.00")
        verify(gateway, never()).cancel(any(), any())
        verify(notificationService, never()).publishPaymentFailedNotification(any())
        verifyCompletedEvents(1)
    }

    private fun givenStoppedPayment() {
        whenever(pointEarnRateStrategy.getEarnRate(any())).thenThrow(IllegalStateException("결과를 저장하기 전에 멈춤"))
            .thenReturn(BigDecimal("0.01"))
        val stopped = runCatching { service().processPayment(request(POINTS), BUYER_ID) }
        assertThat(stopped.isFailure).isTrue()
        assertThat(statuses()).containsExactly("PENDING")
        makeOld()
    }

    private fun givenUsedCoupon() {
        jdbcTemplate.update("UPDATE payments SET coupon_id = ?", COUPON_ID)
        jdbcTemplate.update(
            "INSERT INTO user_coupons (user_id, coupon_id, status, order_id, used_at, created_at, updated_at) VALUES (?, ?, 'USED', ?, NOW(), NOW(), NOW())",
            BUYER_ID, COUPON_ID, ORDER_ID
        )
    }

    private fun makeOld() {
        jdbcTemplate.update("UPDATE payments SET created_at = created_at - INTERVAL 6 MINUTE WHERE status = 'PENDING'")
    }

    private fun scheduler() = StalePendingPaymentScheduler(paymentRepository, service(), STALE_AGE_MS)

    private fun service() = PaymentCommandServiceImpl(
        paymentRepository,
        gateway,
        PaymentEventService(KafkaPaymentEventPublisher(eventPublisher)),
        notificationService,
        CouponCommandServiceImpl(mock(), userCouponRepository, mock(), mock(), mock()),
        PaymentMetrics(SimpleMeterRegistry()),
        pointEarnRateStrategy,
        orderSummaryQueryPort,
        transactionManager,
        PointCommandServiceImpl(pointRepository, pointHistoryRepository, PointDomainService(pointRepository, transactionManager))
    )

    private fun request(pointAmount: BigDecimal = BigDecimal.ZERO) = PaymentRequest(
        orderId = ORDER_ID,
        amount = ORDER_TOTAL,
        method = PaymentMethod.CREDIT_CARD,
        pointAmount = pointAmount
    )

    private fun verifyCompletedEvents(count: Int) {
        verify(eventPublisher, times(count)).publishEvent(any(), any(), eq("PaymentCompleted"), any(), any(), anyOrNull())
    }

    private fun statuses(): List<String> =
        jdbcTemplate.queryForList("SELECT status FROM payments ORDER BY id", String::class.java)

    private fun balance(): BigDecimal =
        jdbcTemplate.queryForObject("SELECT balance FROM points WHERE user_id = ?", BigDecimal::class.java, BUYER_ID)!!

    private fun histories(): List<String> =
        jdbcTemplate.query("SELECT type, amount FROM point_histories WHERE user_id = ? ORDER BY id", { rs, _ ->
            "${rs.getString("type")}:${rs.getBigDecimal("amount").toPlainString()}"
        }, BUYER_ID)

    private fun couponStatus(): String =
        jdbcTemplate.queryForObject("SELECT status FROM user_coupons WHERE user_id = ?", String::class.java, BUYER_ID)!!

    companion object {
        private const val BUYER_ID = 1526L
        private const val ORDER_ID = 15260L
        private const val COUPON_ID = 15261L
        private const val STALE_AGE_MS = 300_000L
        private const val TRANSACTION_ID = "tx-1526"
        private val ORDER_TOTAL = BigDecimal("30000")
        private val POINTS = BigDecimal("3000")
    }
}
