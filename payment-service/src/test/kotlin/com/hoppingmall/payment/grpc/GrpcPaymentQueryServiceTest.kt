package com.hoppingmall.payment.grpc

import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.enum.PaymentStatus
import com.hoppingmall.payment.payment.service.PaymentStatusReader
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever
import org.springframework.dao.CannotAcquireLockException
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.util.Optional

@DisplayName("GrpcPaymentQueryService")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class GrpcPaymentQueryServiceTest {

    @Mock
    private lateinit var paymentRepository: PaymentRepository

    @Mock
    private lateinit var paymentStatusReader: PaymentStatusReader

    @InjectMocks
    private lateinit var service: GrpcPaymentQueryService

    @Test
    fun 주문별_결제_조회는_주문에_걸려_있는_결제의_값을_돌려준다() {
        val active = payment(PAYMENT_ID, couponId = COUPON_ID).also { it.updateStatus(PaymentStatus.SUCCESS, "tx-1") }
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(active)

        val response = runBlocking { service.findPaymentByOrderId(byOrder(ORDER_ID)) }

        assertThat(response.id).isEqualTo(PAYMENT_ID)
        assertThat(response.orderId).isEqualTo(ORDER_ID)
        assertThat(BigDecimal(response.amount)).isEqualByComparingTo(BigDecimal("50000"))
        assertThat(BigDecimal(response.pointAmount)).isEqualByComparingTo(BigDecimal("500"))
        assertThat(response.hasCouponId()).isTrue()
        assertThat(response.couponId).isEqualTo(COUPON_ID)
        assertThat(response.status).isEqualTo("SUCCESS")
    }

    @Test
    fun 주문에_걸려_있는_결제가_없으면_그_주문의_가장_최근_결제를_돌려준다() {
        val failed = payment(OTHER_PAYMENT_ID).also { it.updateStatus(PaymentStatus.FAILED) }
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(null)
        whenever(paymentRepository.findFirstByOrderIdOrderByIdDesc(ORDER_ID)).thenReturn(failed)

        val response = runBlocking { service.findPaymentByOrderId(byOrder(ORDER_ID)) }

        assertThat(response.id).isEqualTo(OTHER_PAYMENT_ID)
        assertThat(response.status).isEqualTo("FAILED")
        assertThat(response.hasCouponId()).isFalse()
    }

    @Test
    fun 주문의_결제가_하나도_없으면_주문별_결제_조회는_NOT_FOUND다() {
        whenever(paymentRepository.findByActiveOrderId(ORDER_ID)).thenReturn(null)
        whenever(paymentRepository.findFirstByOrderIdOrderByIdDesc(ORDER_ID)).thenReturn(null)

        assertThatThrownBy { runBlocking { service.findPaymentByOrderId(byOrder(ORDER_ID)) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
            }
    }

    @Test
    fun 결제_단건_조회는_결제의_값을_돌려주고_쿠폰이_없으면_쿠폰_id를_비워_둔다() {
        whenever(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment(PAYMENT_ID)))

        val response = runBlocking { service.findPaymentById(byId(PAYMENT_ID)) }

        assertThat(response.id).isEqualTo(PAYMENT_ID)
        assertThat(response.orderId).isEqualTo(ORDER_ID)
        assertThat(BigDecimal(response.amount)).isEqualByComparingTo(BigDecimal("50000"))
        assertThat(BigDecimal(response.pointAmount)).isEqualByComparingTo(BigDecimal("500"))
        assertThat(response.hasCouponId()).isFalse()
        assertThat(response.status).isEqualTo("PENDING")
    }

    @Test
    fun 결제가_없으면_결제_단건_조회는_NOT_FOUND다() {
        whenever(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.empty())

        assertThatThrownBy { runBlocking { service.findPaymentById(byId(PAYMENT_ID)) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
            }
    }

    @Test
    fun 진행_중인_변경을_기다린_조회는_읽은_상태를_돌려준다() {
        whenever(paymentStatusReader.findAfterRunningChange(ORDER_ID)).thenReturn("CANCELLED")

        val response = runBlocking { service.findPaymentStatusAfterRunningChange(byOrder(ORDER_ID)) }

        assertThat(response.status).isEqualTo("CANCELLED")
    }

    @Test
    fun 진행_중인_변경을_기다린_조회도_결제가_없으면_NOT_FOUND다() {
        whenever(paymentStatusReader.findAfterRunningChange(ORDER_ID)).thenReturn(null)

        assertThatThrownBy { runBlocking { service.findPaymentStatusAfterRunningChange(byOrder(ORDER_ID)) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.NOT_FOUND)
            }
    }

    @Test
    fun 변경이_끝나기를_기다리다_포기하면_ABORTED다() {
        whenever(paymentStatusReader.findAfterRunningChange(ORDER_ID)).thenThrow(CannotAcquireLockException("잠금 대기 초과"))

        assertThatThrownBy { runBlocking { service.findPaymentStatusAfterRunningChange(byOrder(ORDER_ID)) } }
            .isInstanceOfSatisfying(StatusException::class.java) {
                assertThat(it.status.code).isEqualTo(Status.Code.ABORTED)
            }
    }

    private fun byOrder(orderId: Long) = PaymentOrderIdRequest.newBuilder().setOrderId(orderId).build()

    private fun byId(paymentId: Long) = PaymentIdRequest.newBuilder().setPaymentId(paymentId).build()

    private fun payment(id: Long, couponId: Long? = null): Payment =
        Payment.create(
            orderId = ORDER_ID, userId = USER_ID, amount = BigDecimal("50000"),
            method = PaymentMethod.CREDIT_CARD, pointAmount = BigDecimal("500"), couponId = couponId
        ).also { ReflectionTestUtils.setField(it, "id", id) }

    companion object {
        private const val ORDER_ID = 10L
        private const val USER_ID = 3L
        private const val PAYMENT_ID = 5L
        private const val OTHER_PAYMENT_ID = 4L
        private const val COUPON_ID = 7L
    }
}
