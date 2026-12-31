package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.payment.grpc.CancelPaymentByOrderRequest
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse
import com.hoppingmall.payment.grpc.PaymentCommandServiceGrpc
import io.grpc.Context
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class PaymentCancelAnswerServer(
    @Volatile private var answer: (StreamObserver<CancelPaymentByOrderResponse>) -> Unit = noPayment()
) : PaymentCommandServiceGrpc.PaymentCommandServiceImplBase(), AutoCloseable {

    val received = CopyOnWriteArrayList<Long>()
    val timeLeft = CopyOnWriteArrayList<Duration>()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0)).addService(this).build().start()
    private val channel: ManagedChannel = NettyChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()

    val port: Int = server.port
    val stub: PaymentCommandServiceGrpc.PaymentCommandServiceBlockingStub = PaymentCommandServiceGrpc.newBlockingStub(channel)

    fun answers(answer: (StreamObserver<CancelPaymentByOrderResponse>) -> Unit) {
        received.clear()
        timeLeft.clear()
        this.answer = answer
    }

    override fun cancelPaymentByOrder(request: CancelPaymentByOrderRequest, observer: StreamObserver<CancelPaymentByOrderResponse>) {
        Context.current().deadline?.let { timeLeft.add(Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS))) }
        received.add(request.orderId)
        answer(observer)
    }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    companion object {
        fun outcome(build: CancelPaymentByOrderResponse.Builder.() -> Unit): (StreamObserver<CancelPaymentByOrderResponse>) -> Unit = {
            it.onNext(CancelPaymentByOrderResponse.newBuilder().apply(build).build())
            it.onCompleted()
        }

        fun cancelled(already: Boolean = false) = outcome { cancelledBuilder.already = already }

        fun noPayment() = outcome { noPayment = CancelPaymentByOrderResponse.NoPayment.getDefaultInstance() }

        fun pending() = outcome { pending = CancelPaymentByOrderResponse.Pending.getDefaultInstance() }

        fun notCancellable(status: String = "FAILED") = outcome { notCancellableBuilder.status = status }

        fun failure(code: Status.Code, errorCode: String? = null): (StreamObserver<CancelPaymentByOrderResponse>) -> Unit = {
            val trailers = Metadata()
            if (errorCode != null) trailers.put(GrpcErrorTrailers.ERROR_CODE, errorCode)
            it.onError(code.toStatus().asRuntimeException(trailers))
        }
    }
}
