package com.hoppingmall.payment.port

import com.hoppingmall.order.grpc.CloseOrderRequest
import com.hoppingmall.order.grpc.CloseOrderResponse
import com.hoppingmall.order.grpc.OrderCommandServiceGrpc
import io.grpc.Channel
import io.grpc.Status
import io.grpc.stub.StreamObserver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GrpcOrderCommandCallee(private val channel: () -> Channel) : CommandCallee, AutoCloseable {

    private val planned = ArrayDeque<CalleeOutcome>()
    private val server = OrderCloseAnswerServer { answer(it, nextOutcome()) }

    @Volatile
    private var relay: TcpRelay? = TcpRelay(server.port)

    @Volatile
    private var released = CountDownLatch(1)

    private val port: Int = relay!!.port

    val address: String = "static://127.0.0.1:$port"

    override val received: List<ReceivedCommand>
        get() = server.received.toList()

    override fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome) {
        check(kind == CommandKind.CLOSE_ORDER) { "주문 서비스가 받는 명령이 아니다: $kind" }
        synchronized(planned) {
            planned.clear()
            planned.addAll(outcomes)
        }
    }

    override fun refusesConnections() {
        relay?.close()
        relay = null
    }

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        synchronized(planned) { planned.clear() }
        if (relay == null) relay = TcpRelay(server.port, port)
        runCatching { probe() }.recoverCatching { probe() }.getOrThrow()
        server.received.clear()
    }

    override fun close() {
        released.countDown()
        relay?.close()
        server.close()
    }

    private fun probe() {
        OrderCommandServiceGrpc.newBlockingStub(channel())
            .withWaitForReady()
            .withDeadlineAfter(20, TimeUnit.SECONDS)
            .closeOrder(CloseOrderRequest.getDefaultInstance())
    }

    private fun nextOutcome(): CalleeOutcome = synchronized(planned) {
        if (planned.size > 1) planned.removeFirst() else planned.firstOrNull()
    } ?: CalleeOutcome.Done

    private fun answer(observer: StreamObserver<CloseOrderResponse>, outcome: CalleeOutcome) {
        when (outcome) {
            CalleeOutcome.Done -> OrderCloseAnswerServer.closed()(observer)
            is CalleeOutcome.Refused -> answerOf(outcome.refusal)(observer)
            CalleeOutcome.Failed -> OrderCloseAnswerServer.failure(Status.Code.INTERNAL, "S001")(observer)
            CalleeOutcome.TemporarilyUnavailable -> OrderCloseAnswerServer.failure(Status.Code.INTERNAL, "UNAVAILABLE")(observer)
            CalleeOutcome.ConnectionLost -> relay!!.dropConnections()
            CalleeOutcome.NoAnswer -> released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun answerOf(refusal: Refusal): CloseAnswer = when (refusal) {
        Refusal.ORDER_NOT_FOUND -> OrderCloseAnswerServer.noOrder()
        Refusal.REFUND_NOT_COMPLETED -> OrderCloseAnswerServer.refundIncomplete()
        Refusal.ORDER_NOT_CLOSABLE -> OrderCloseAnswerServer.notClosable()
        Refusal.MALFORMED_REQUEST -> OrderCloseAnswerServer.failure(Status.Code.INVALID_ARGUMENT, refusal.code)
        Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> OrderCloseAnswerServer.failure(Status.Code.INTERNAL, refusal.code)
        Refusal.CALLER_NOT_TRUSTED -> OrderCloseAnswerServer.failure(Status.Code.UNAUTHENTICATED)
        Refusal.INVENTORY_NOT_FOUND, Refusal.INVALID_STOCK_CHANGE_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.BUSY ->
            error("주문 서비스의 거절이 아니다: $refusal")
    }

    private companion object {
        const val LONGER_THAN_ANY_CALLER_WAITS_SECONDS = 60L
    }
}
