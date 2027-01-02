package com.hoppingmall.payment.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.grpc.Channel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GrpcProductCommandCallee(private val channel: () -> Channel) : CommandCallee, AutoCloseable {

    private val planned = ConcurrentHashMap<CommandKind, ArrayDeque<CalleeOutcome>>()
    private val requests = CopyOnWriteArrayList<ReceivedCommand>()
    private val server = ProductCommandServer(::handle)

    @Volatile
    private var relay: TcpRelay? = TcpRelay(server.port)

    @Volatile
    private var released = CountDownLatch(1)

    private val port: Int = relay!!.port

    val address: String = "static://127.0.0.1:$port"

    override val received: List<ReceivedCommand>
        get() = requests.toList()

    override fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome) {
        planned[kind] = ArrayDeque(outcomes.toList())
    }

    override fun refusesConnections() {
        relay?.close()
        relay = null
    }

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        planned.clear()
        if (relay == null) relay = TcpRelay(server.port, port)
        runCatching { probe() }.recoverCatching { probe() }.getOrThrow()
        requests.clear()
    }

    override fun close() {
        released.countDown()
        relay?.close()
        server.close()
    }

    private fun probe() {
        InventoryCommandServiceGrpc.newBlockingStub(channel())
            .withWaitForReady()
            .withDeadlineAfter(20, TimeUnit.SECONDS)
            .increaseStock(IncreaseStockRequest.getDefaultInstance())
    }

    private fun handle(command: ReceivedCommand) {
        requests.add(command)
        when (val outcome = nextOutcome(command.kind)) {
            CalleeOutcome.Done -> Unit
            is CalleeOutcome.Refused -> throw answerOf(outcome.refusal)
            CalleeOutcome.Failed -> throw failure(Status.INTERNAL, "S001")
            CalleeOutcome.TemporarilyUnavailable -> throw failure(Status.INTERNAL, "UNAVAILABLE")
            CalleeOutcome.ConnectionLost -> relay!!.dropConnections()
            CalleeOutcome.NoAnswer -> released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun nextOutcome(kind: CommandKind): CalleeOutcome {
        val outcomes = planned[kind] ?: return CalleeOutcome.Done
        return synchronized(outcomes) { if (outcomes.size > 1) outcomes.removeFirst() else outcomes.first() }
    }

    private fun answerOf(refusal: Refusal): StatusRuntimeException = when (refusal) {
        Refusal.INVENTORY_NOT_FOUND -> failure(Status.NOT_FOUND, refusal.code)
        Refusal.INVALID_STOCK_CHANGE_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_REQUEST ->
            failure(Status.INVALID_ARGUMENT, refusal.code)
        Refusal.BUSY -> failure(Status.ABORTED, refusal.code)
        Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> failure(Status.INTERNAL, refusal.code)
        Refusal.CALLER_NOT_TRUSTED -> failure(Status.UNAUTHENTICATED, null)
        Refusal.ORDER_NOT_FOUND, Refusal.REFUND_NOT_COMPLETED, Refusal.ORDER_NOT_CLOSABLE ->
            error("상품 서비스의 거절이 아니다: $refusal")
    }

    private fun failure(status: Status, errorCode: String?): StatusRuntimeException =
        status.asRuntimeException(Metadata().apply { errorCode?.let { put(GrpcErrorTrailers.ERROR_CODE, it) } })

    private companion object {
        const val LONGER_THAN_ANY_CALLER_WAITS_SECONDS = 60L
    }
}
