package com.hoppingmall.order.port

import com.hoppingmall.payment.grpc.CancelPaymentByOrderRequest
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse
import com.hoppingmall.payment.grpc.PaymentCommandServiceGrpc
import io.grpc.Channel
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GrpcPaymentCallee(private val channel: () -> Channel) : CommandCallee, AutoCloseable {

    private val requests = CopyOnWriteArrayList<ReceivedCommand>()
    private val planned = ArrayDeque<CalleeOutcome>()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        .addService(CancelService())
        .intercept(TokenReader())
        .build()
        .start()
    private val relay = CuttableRelay(server.port)

    @Volatile
    private var released = CountDownLatch(1)

    val address: String = "static://127.0.0.1:${relay.port}"

    override val received: List<ReceivedCommand>
        get() = requests.toList()

    override fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome) {
        check(kind == CommandKind.CANCEL_PAYMENT) { "결제 서비스가 받는 명령이 아니다: $kind" }
        synchronized(planned) {
            planned.clear()
            planned.addAll(outcomes)
        }
    }

    override fun refusesConnections() = relay.close()

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        synchronized(planned) { planned.clear() }
        relay.open()
        waitUntilReachable()
        requests.clear()
    }

    override fun close() {
        released.countDown()
        relay.close()
        server.shutdownNow()
    }

    private fun waitUntilReachable() {
        runCatching { probe() }.recoverCatching { probe() }.getOrThrow()
    }

    private fun probe() {
        PaymentCommandServiceGrpc.newBlockingStub(channel())
            .withWaitForReady()
            .withDeadlineAfter(20, TimeUnit.SECONDS)
            .cancelPaymentByOrder(CancelPaymentByOrderRequest.getDefaultInstance())
    }

    private fun nextOutcome(): CalleeOutcome = synchronized(planned) {
        if (planned.size > 1) planned.removeFirst() else planned.firstOrNull()
    } ?: CalleeOutcome.Done

    private fun answer(observer: StreamObserver<CancelPaymentByOrderResponse>, outcome: CalleeOutcome) {
        when (outcome) {
            CalleeOutcome.Done -> PaymentCancelAnswerServer.cancelled()(observer)
            is CalleeOutcome.Refused -> refuse(observer, outcome.refusal)
            CalleeOutcome.Failed -> fail(observer, Status.Code.INTERNAL, "S001")
            CalleeOutcome.TemporarilyUnavailable -> fail(observer, Status.Code.INTERNAL, "UNAVAILABLE")
            CalleeOutcome.NoContent -> PaymentCancelAnswerServer.outcome {}(observer)
            CalleeOutcome.ConnectionLost -> relay.cut()
            CalleeOutcome.NoAnswer -> released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
            is CalleeOutcome.After -> {
                outcome.action()
                answer(observer, outcome.outcome)
            }
            is CalleeOutcome.Reserved, is CalleeOutcome.Confirmed -> error("결제 취소의 답이 아니다: $outcome")
        }
    }

    private fun refuse(observer: StreamObserver<CancelPaymentByOrderResponse>, refusal: Refusal) = when (refusal) {
        Refusal.PAYMENT_NOT_FOUND -> PaymentCancelAnswerServer.noPayment()(observer)
        Refusal.PAYMENT_IN_PROGRESS -> PaymentCancelAnswerServer.pending()(observer)
        Refusal.PAYMENT_NOT_CANCELLABLE -> PaymentCancelAnswerServer.notCancellable()(observer)
        Refusal.MALFORMED_REQUEST -> fail(observer, Status.Code.INVALID_ARGUMENT, refusal.code)
        Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> fail(observer, Status.Code.INTERNAL, refusal.code)
        Refusal.CALLER_NOT_TRUSTED -> fail(observer, Status.Code.UNAUTHENTICATED)
        else -> error("결제 취소의 거절이 아니다: $refusal")
    }

    private fun fail(observer: StreamObserver<CancelPaymentByOrderResponse>, code: Status.Code, errorCode: String? = null) =
        PaymentCancelAnswerServer.failure(code, errorCode)(observer)

    private inner class CancelService : PaymentCommandServiceGrpc.PaymentCommandServiceImplBase() {
        override fun cancelPaymentByOrder(request: CancelPaymentByOrderRequest, observer: StreamObserver<CancelPaymentByOrderResponse>) {
            requests.add(ReceivedCommand(CommandKind.CANCEL_PAYMENT, orderId = request.orderId, internalToken = INTERNAL_TOKEN.get()))
            answer(observer, nextOutcome())
        }
    }

    private class TokenReader : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> =
            Contexts.interceptCall(Context.current().withValue(INTERNAL_TOKEN, headers.get(INTERNAL_TOKEN_HEADER)), call, headers, next)
    }

    private companion object {
        const val LONGER_THAN_ANY_CALLER_WAITS_SECONDS = 60L
        val INTERNAL_TOKEN: Context.Key<String> = Context.key("internal-token")
        val INTERNAL_TOKEN_HEADER: Metadata.Key<String> = Metadata.Key.of("x-internal-token", Metadata.ASCII_STRING_MARSHALLER)
    }
}
