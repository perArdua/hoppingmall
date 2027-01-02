package com.hoppingmall.payment.payment.service

import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.grpc.PaymentCommandServer
import com.hoppingmall.payment.internal.CallerAnswer
import com.hoppingmall.payment.internal.GrpcPaymentCommandCaller
import com.hoppingmall.payment.internal.HttpPaymentCommandCaller
import com.hoppingmall.payment.internal.PaymentCommandCaller
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.point.domain.Point
import com.hoppingmall.payment.point.domain.PointHistory
import com.hoppingmall.payment.point.domain.PointHistoryRepository
import com.hoppingmall.payment.point.domain.PointRepository
import com.hoppingmall.payment.point.enum.PointType
import com.hoppingmall.payment.point.service.PointCommandServiceImpl
import com.hoppingmall.payment.point.service.PointDomainService
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.mock
import org.springframework.aop.framework.ProxyFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("주문별 결제 취소가 결제 행의 잠금을 기다린 뒤 답하는 값 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentCancelByOrderMySqlIntegrationTest : MySqlJpaTestSupport() {

    enum class Transport { HTTP, GRPC }

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var pointRepository: PointRepository

    @Autowired
    private lateinit var pointHistoryRepository: PointHistoryRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val published = CopyOnWriteArrayList<String>()

    @Volatile
    private var failsToPublish = false

    private val recorder = object : TransactionalEventPublisher {
        override fun publishEvent(
            aggregateType: String,
            aggregateId: String,
            eventType: String,
            eventData: Any,
            topic: String,
            partitionKey: String?
        ) {
            if (failsToPublish) throw IllegalStateException("이벤트 저장 실패")
            published.add(eventType)
        }
    }

    private lateinit var service: PaymentCommandService
    private lateinit var server: PaymentCommandServer

    @BeforeEach
    fun setUp() {
        listOf("point_histories", "points", "payments").forEach { jdbcTemplate.update("DELETE FROM $it") }
        service = transactional(
            PaymentCommandServiceImpl(
                paymentRepository,
                mock(),
                PaymentEventService(KafkaPaymentEventPublisher(recorder)),
                mock(),
                mock(),
                PaymentMetrics(SimpleMeterRegistry()),
                mock(),
                mock(),
                transactionManager,
                PointCommandServiceImpl(
                    pointRepository, pointHistoryRepository, PointDomainService(pointRepository, transactionManager)
                )
            )
        )
        server = PaymentCommandServer(service)
    }

    @AfterEach
    fun stopServer() = server.close()

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 잠금을_기다리는_동안_결제가_실패로_끝나면_결제_없음이_아니라_PAY006이다(transport: Transport) {
        val payment = saved(PaymentStatus.PENDING)

        val answer = cancelWhileLocked(transport) {
            jdbcTemplate.update("UPDATE payments SET status = 'FAILED', active_order_id = NULL WHERE id = ?", payment.id)
        }

        assertThat(answer).isEqualTo(CallerAnswer.Refused("PAY006"))
        assertThat(statusOf(payment)).isEqualTo("FAILED")
        assertThat(published).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 잠금을_기다리는_동안_결제가_성공으로_끝나면_취소하고_포인트를_되돌린다(transport: Transport) {
        val payment = saved(PaymentStatus.PENDING)

        val answer = cancelWhileLocked(transport) {
            jdbcTemplate.update("UPDATE payments SET status = 'SUCCESS', transaction_id = 'tx-c8' WHERE id = ?", payment.id)
        }

        assertThat(answer).isEqualTo(CallerAnswer.Cancelled)
        assertThat(statusOf(payment)).isEqualTo("CANCELLED")
        assertThat(balance()).isEqualByComparingTo("10000")
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 잠금을_기다리는_동안_결제가_사라지면_결제_없음이다(transport: Transport) {
        val payment = saved(PaymentStatus.SUCCESS)

        val answer = cancelWhileLocked(transport) {
            jdbcTemplate.update("DELETE FROM payments WHERE id = ?", payment.id)
        }

        assertThat(answer).isEqualTo(CallerAnswer.NoPayment)
        assertThat(balance()).isEqualByComparingTo("7000")
        assertThat(published).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 도중에_실패하면_취소와_포인트_되돌리기가_모두_남지_않는다(transport: Transport) {
        val payment = saved(PaymentStatus.SUCCESS)
        failsToPublish = true

        assertThat(caller(transport).cancelByOrder(ORDER_ID)).isEqualTo(CallerAnswer.Refused("C002"))

        assertThat(statusOf(payment)).isEqualTo("SUCCESS")
        assertThat(balance()).isEqualByComparingTo("7000")
    }

    @Test
    fun 같은_주문을_동시에_두_번_취소하면_한_번만_취소하고_뒤에_온_쪽이_이미_취소됨을_듣는다() {
        saved(PaymentStatus.SUCCESS)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = holdLock(held, release) {}
        assertThat(held.await(20, TimeUnit.SECONDS)).isTrue()

        val cancels = List(2) { executor.submit(Callable { server.cancelByOrder(ORDER_ID) }) }
        awaitWaiting(2, cancels)
        release.countDown()
        holder.get(30, TimeUnit.SECONDS)

        assertThat(cancels.map { it.get(30, TimeUnit.SECONDS).cancelled.already }).containsExactlyInAnyOrder(false, true)
        assertThat(published.count { it == "PaymentCancelled" }).isEqualTo(1)
        assertThat(balance()).isEqualByComparingTo("10000")
    }

    private fun cancelWhileLocked(transport: Transport, change: () -> Unit): CallerAnswer {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = holdLock(held, release, change)
        assertThat(held.await(20, TimeUnit.SECONDS)).isTrue()

        val cancelling = executor.submit(Callable { caller(transport).cancelByOrder(ORDER_ID) })
        awaitWaiting(1, listOf(cancelling))
        release.countDown()
        holder.get(30, TimeUnit.SECONDS)
        return cancelling.get(30, TimeUnit.SECONDS)
    }

    private fun holdLock(held: CountDownLatch, release: CountDownLatch, change: () -> Unit): Future<*> = executor.submit {
        TransactionTemplate(transactionManager).executeWithoutResult {
            jdbcTemplate.queryForList("SELECT id FROM payments WHERE order_id = ? FOR UPDATE", ORDER_ID)
            change()
            held.countDown()
            release.await(20, TimeUnit.SECONDS)
        }
    }

    private fun awaitWaiting(transactions: Int, pending: List<Future<*>>) {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            if (waitingTransactions() >= transactions) return
            assertThat(pending).noneMatch { it.isDone }
            Thread.sleep(10)
        }
        throw AssertionError("취소 ${transactions}건이 15초 안에 payments 잠금을 기다리지 않았다")
    }

    private fun waitingTransactions(): Int =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits",
            Int::class.java
        )!!

    private fun caller(transport: Transport): PaymentCommandCaller = when (transport) {
        Transport.HTTP -> HttpPaymentCommandCaller(paymentRepository, service)
        Transport.GRPC -> GrpcPaymentCommandCaller(server)
    }

    private fun transactional(target: PaymentCommandService): PaymentCommandService =
        ProxyFactory(target).apply {
            addAdvice(TransactionInterceptor(transactionManager, AnnotationTransactionAttributeSource()))
        }.proxy as PaymentCommandService

    private fun saved(status: PaymentStatus): Payment {
        val payment = Payment.create(
            orderId = ORDER_ID,
            userId = USER_ID,
            amount = BigDecimal("27000"),
            method = PaymentMethod.CREDIT_CARD,
            pointAmount = BigDecimal("3000")
        )
        if (status == PaymentStatus.SUCCESS) {
            payment.updateStatus(PaymentStatus.SUCCESS, transactionId = "tx-c8", completedAt = LocalDateTime.now())
        }
        val saved = paymentRepository.save(payment)
        pointRepository.save(Point(userId = USER_ID, balance = BigDecimal("7000")))
        pointHistoryRepository.save(
            PointHistory(
                userId = USER_ID,
                amount = BigDecimal("-3000"),
                type = PointType.USE,
                reason = "결제 포인트 사용",
                orderId = ORDER_ID,
                paymentId = saved.id,
                eventId = "use-${saved.id}"
            )
        )
        return saved
    }

    private fun statusOf(payment: Payment): String =
        jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String::class.java, payment.id)!!

    private fun balance(): BigDecimal =
        jdbcTemplate.queryForObject("SELECT balance FROM points WHERE user_id = ?", BigDecimal::class.java, USER_ID)!!

    companion object {
        private const val USER_ID = 1467L
        private const val ORDER_ID = 14670L
    }
}
