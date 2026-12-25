package com.hoppingmall.order.grpc

import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.payment.grpc.PaymentIdRequest
import com.hoppingmall.payment.grpc.PaymentOrderIdRequest
import com.hoppingmall.payment.grpc.PaymentQueryServiceGrpc
import com.hoppingmall.payment.grpc.PaymentResponse
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@DisplayName("GrpcPaymentQueryAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcPaymentQueryAdapterTest {

    private val service = FakePaymentQueryService()
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name).addService(service).build().start()
        channel = InProcessChannelBuilder.forName(name).build()
    }

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
        server.shutdownNow()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun 주문별_결제_조회는_주문_id를_보내고_응답의_값을_모두_옮긴다() {
        service.response = payment().build()

        val info = adapter().findByOrderId(ORDER_ID)

        assertThat(service.requestedOrderIds).containsExactly(ORDER_ID)
        assertThat(service.requestedPaymentIds).isEmpty()
        assertThat(info).isEqualTo(paymentInfo(couponId = null))
    }

    @Test
    fun 조회_불가를_구분하는_주문별_결제_조회도_주문_id를_보내고_같은_결제_정보를_돌려준다() {
        service.response = payment().build()

        val info = adapter().findByOrderIdOrThrowIfUnavailable(ORDER_ID)

        assertThat(service.requestedOrderIds).containsExactly(ORDER_ID)
        assertThat(service.requestedPaymentIds).isEmpty()
        assertThat(info).isEqualTo(paymentInfo(couponId = null))
    }

    @Test
    fun 결제_단건_조회는_결제_id를_보내고_쿠폰_id까지_옮긴다() {
        service.response = payment().setCouponId(COUPON_ID).build()

        val info = adapter().findById(PAYMENT_ID)

        assertThat(service.requestedPaymentIds).containsExactly(PAYMENT_ID)
        assertThat(service.requestedOrderIds).isEmpty()
        assertThat(info).isEqualTo(paymentInfo(couponId = COUPON_ID))
    }

    @Test
    fun 결제_서비스가_NOT_FOUND로_답하면_세_조회_모두_결제_없음으로_null이다() {
        service.failure = Status.NOT_FOUND

        assertThat(adapter().findByOrderId(ORDER_ID)).isNull()
        assertThat(adapter().findByOrderIdOrThrowIfUnavailable(ORDER_ID)).isNull()
        assertThat(adapter().findById(PAYMENT_ID)).isNull()
    }

    private fun adapter() = GrpcPaymentQueryAdapter(PaymentQueryServiceGrpc.newBlockingStub(channel))

    private fun payment() = PaymentResponse.newBuilder()
        .setId(PAYMENT_ID)
        .setOrderId(ORDER_ID)
        .setAmount("50000.00")
        .setPointAmount("500.00")
        .setStatus("SUCCESS")

    private fun paymentInfo(couponId: Long?) = PaymentInfo(
        id = PAYMENT_ID, orderId = ORDER_ID, amount = BigDecimal("50000.00"),
        pointAmount = BigDecimal("500.00"), couponId = couponId, status = "SUCCESS"
    )

    private class FakePaymentQueryService : PaymentQueryServiceGrpc.PaymentQueryServiceImplBase() {
        val requestedOrderIds = CopyOnWriteArrayList<Long>()
        val requestedPaymentIds = CopyOnWriteArrayList<Long>()

        @Volatile
        var response: PaymentResponse = PaymentResponse.getDefaultInstance()

        @Volatile
        var failure: Status? = null

        override fun findPaymentByOrderId(request: PaymentOrderIdRequest, responseObserver: StreamObserver<PaymentResponse>) {
            requestedOrderIds.add(request.orderId)
            reply(responseObserver)
        }

        override fun findPaymentById(request: PaymentIdRequest, responseObserver: StreamObserver<PaymentResponse>) {
            requestedPaymentIds.add(request.paymentId)
            reply(responseObserver)
        }

        private fun reply(responseObserver: StreamObserver<PaymentResponse>) {
            val failed = failure
            if (failed != null) {
                responseObserver.onError(failed.asRuntimeException())
                return
            }
            responseObserver.onNext(response)
            responseObserver.onCompleted()
        }
    }

    companion object {
        private const val ORDER_ID = 10L
        private const val PAYMENT_ID = 5L
        private const val COUPON_ID = 7L
    }
}
