package com.hoppingmall.payment.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.order.grpc.CloseOrderRequest
import com.hoppingmall.order.grpc.CloseOrderResponse
import com.hoppingmall.order.grpc.OrderCommandServiceGrpc
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

typealias CloseAnswer = (StreamObserver<CloseOrderResponse>) -> Unit

class OrderCloseAnswerServer(
    @Volatile private var answer: CloseAnswer = closed()
) : OrderCommandServiceGrpc.OrderCommandServiceImplBase(), AutoCloseable {

    val received = CopyOnWriteArrayList<ReceivedCommand>()
    val timeLeft = CopyOnWriteArrayList<Duration>()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress(LOOPBACK, 0))
        .addService(this)
        .intercept(TokenReader())
        .build()
        .start()

    val port: Int = server.port

    private val channel: ManagedChannel by lazy { NettyChannelBuilder.forAddress(LOOPBACK, port).usePlaintext().build() }

    val stub: OrderCommandServiceGrpc.OrderCommandServiceBlockingStub
        get() = OrderCommandServiceGrpc.newBlockingStub(channel)

    fun answers(answer: CloseAnswer) {
        received.clear()
        timeLeft.clear()
        this.answer = answer
    }

    override fun closeOrder(request: CloseOrderRequest, observer: StreamObserver<CloseOrderResponse>) {
        Context.current().deadline?.let { timeLeft.add(Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS))) }
        received.add(ReceivedCommand(CommandKind.CLOSE_ORDER, request.orderId, internalToken = INTERNAL_TOKEN.get()))
        answer(observer)
    }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    private class TokenReader : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> =
            Contexts.interceptCall(Context.current().withValue(INTERNAL_TOKEN, headers.get(INTERNAL_TOKEN_HEADER)), call, headers, next)
    }

    companion object {
        private const val LOOPBACK = "127.0.0.1"
        private val INTERNAL_TOKEN: Context.Key<String> = Context.key("internal-token")
        private val INTERNAL_TOKEN_HEADER: Metadata.Key<String> = Metadata.Key.of("x-internal-token", Metadata.ASCII_STRING_MARSHALLER)

        fun outcome(build: CloseOrderResponse.Builder.() -> Unit): CloseAnswer = {
            it.onNext(CloseOrderResponse.newBuilder().apply(build).build())
            it.onCompleted()
        }

        fun closed(already: Boolean = false) = outcome { closedBuilder.already = already }

        fun noOrder() = outcome { noOrder = CloseOrderResponse.NoOrder.getDefaultInstance() }

        fun refundIncomplete() = outcome { refundIncomplete = CloseOrderResponse.RefundIncomplete.getDefaultInstance() }

        fun notClosable(status: String = "CANCEL_FAILED") = outcome { notClosableBuilder.status = status }

        fun failure(code: Status.Code, errorCode: String? = null): CloseAnswer = {
            val trailers = Metadata()
            if (errorCode != null) trailers.put(GrpcErrorTrailers.ERROR_CODE, errorCode)
            it.onError(code.toStatus().asRuntimeException(trailers))
        }
    }
}
