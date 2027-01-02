package com.hoppingmall.payment.payment.service

import com.hoppingmall.payment.config.PaymentMetrics
import com.hoppingmall.payment.grpc.GrpcPaymentQueryService
import com.hoppingmall.payment.grpc.PaymentOrderIdRequest
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.port.OrderSummary
import com.hoppingmall.payment.port.OrderSummaryQueryPort
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import io.grpc.Status
import io.grpc.StatusException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@DisplayName("진행 중인 결제 변경을 기다린 뒤 답하는 결제 상태 조회 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class PaymentStatusAfterRunningChangeMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val askedOrder = CountDownLatch(1)
    private val answerOrder = CountDownLatch(1)

    private lateinit var query: GrpcPaymentQueryService

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM payments")
        query = GrpcPaymentQueryService(paymentRepository, PaymentStatusReader(jdbcTemplate, transactionManager))
    }

    @Test
    fun 직접_취소가_주문의_답을_기다리는_사이에_물으면_취소가_끝나기를_기다려_CANCELLED로_답한다() {
        val payment = save(PaymentStatus.SUCCESS)
        val cancelling = executor.submit(Callable { cancellingService().cancelPayment(payment.id!!, USER_ID) })
        assertThat(askedOrder.await(20, TimeUnit.SECONDS)).isTrue()

        assertThat(runBlocking { query.findPaymentByOrderId(request()) }.status).isEqualTo("SUCCESS")
        val enteredAt = AtomicLong()
        val asking = executor.submit(Callable {
            enteredAt.set(System.currentTimeMillis())
            statusAfterRunningChange()
        })
        awaitLockWait(asking, enteredAt, "결제 상태 조회", "payments")
        answerOrder.countDown()

        assertThat(asking.get(20, TimeUnit.SECONDS)).isEqualTo("CANCELLED")
        assertThat(cancelling.get(20, TimeUnit.SECONDS).status).isEqualTo(PaymentStatus.CANCELLED)
    }

    @Test
    fun 변경이_오래_끝나지_않으면_부르는_쪽의_기한인_5초_전에_ABORTED로_포기하고_연결의_잠금_대기_시간을_되돌린다() {
        save(PaymentStatus.SUCCESS)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = executor.submit {
            TransactionTemplate(transactionManager).executeWithoutResult {
                jdbcTemplate.queryForList("SELECT id FROM payments WHERE order_id = ? FOR UPDATE", ORDER_ID)
                held.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        }
        assertThat(held.await(20, TimeUnit.SECONDS)).isTrue()

        TransactionTemplate(transactionManager).executeWithoutResult { transaction ->
            val startedAt = System.nanoTime()
            val failure = catchThrowable { statusAfterRunningChange() }
            val waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertThat(failure).isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.ABORTED)
            }
            assertThat(waitedMillis).isBetween(2_000L, 4_900L)
            assertThat(lockWaitSeconds("SESSION")).isEqualTo(lockWaitSeconds("GLOBAL"))
            transaction.setRollbackOnly()
        }
        release.countDown()
        holder.get(20, TimeUnit.SECONDS)
    }

    @Test
    fun 실패한_결제가_뒤에_있어도_주문에_걸려_있는_결제의_상태로_답한다() {
        save(PaymentStatus.SUCCESS)
        save(PaymentStatus.FAILED)

        assertThat(statusAfterRunningChange()).isEqualTo("SUCCESS")
    }

    @Test
    fun 주문에_걸려_있는_결제가_없으면_가장_최근_결제의_상태로_답하고_결제가_없으면_NOT_FOUND다() {
        assertThat(catchThrowable { statusAfterRunningChange() }).isInstanceOfSatisfying(StatusException::class.java) {
            assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
        }

        save(PaymentStatus.FAILED)

        assertThat(statusAfterRunningChange()).isEqualTo("FAILED")
    }

    private fun statusAfterRunningChange(): String =
        runBlocking { query.findPaymentStatusAfterRunningChange(request()) }.status

    private fun request() = PaymentOrderIdRequest.newBuilder().setOrderId(ORDER_ID).build()

    private fun lockWaitSeconds(scope: String): Long =
        jdbcTemplate.queryForObject("SELECT @@$scope.innodb_lock_wait_timeout", Long::class.java)!!

    private fun cancellingService(): PaymentCommandService {
        val orderStillPaying = object : OrderSummaryQueryPort {
            override fun findOrder(orderId: Long): OrderSummary {
                askedOrder.countDown()
                answerOrder.await(20, TimeUnit.SECONDS)
                return OrderSummary(orderId = orderId, buyerId = USER_ID, totalAmount = AMOUNT, status = "PAYING")
            }
        }
        val service = PaymentCommandServiceImpl(
            paymentRepository, mock(), mock(), mock(), mock(), PaymentMetrics(SimpleMeterRegistry()), mock(),
            orderStillPaying, transactionManager, mock()
        )
        return ProxyFactory(service).apply {
            addAdvice(TransactionInterceptor(transactionManager, AnnotationTransactionAttributeSource()))
        }.proxy as PaymentCommandService
    }

    private fun save(status: PaymentStatus): Payment {
        val payment = Payment.create(orderId = ORDER_ID, userId = USER_ID, amount = AMOUNT, method = PaymentMethod.CREDIT_CARD)
        payment.updateStatus(status, transactionId = "tx-$status", completedAt = LocalDateTime.now())
        return paymentRepository.saveAndFlush(payment)
    }

    companion object {
        private const val ORDER_ID = 4931L
        private const val USER_ID = 7L
        private val AMOUNT = BigDecimal("27000")
    }
}
