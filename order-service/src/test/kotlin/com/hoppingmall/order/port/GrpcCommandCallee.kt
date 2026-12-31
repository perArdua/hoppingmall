package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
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
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GrpcCommandCallee(private val channel: () -> Channel) : CommandCallee, AutoCloseable {

    private val requests = CopyOnWriteArrayList<ReceivedCommand>()
    private val http = HttpCommandCallee(requests)
    private val planned = ArrayDeque<CalleeOutcome>()
    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        .addService(ReserveService())
        .intercept(TokenReader())
        .build()
        .start()
    private val relay = CuttableRelay(server.port)

    @Volatile
    private var released = CountDownLatch(1)

    val grpcAddress: String = "static://127.0.0.1:${relay.port}"
    val httpUrl: String = http.url

    override val received: List<ReceivedCommand>
        get() = requests.toList()

    override fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome) {
        if (kind != CommandKind.RESERVE) return http.willAnswer(kind, *outcomes)
        synchronized(planned) {
            planned.clear()
            planned.addAll(outcomes)
        }
    }

    override fun refusesConnections() {
        http.refusesConnections()
        relay.close()
    }

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        synchronized(planned) { planned.clear() }
        relay.open()
        waitUntilReachable()
        http.forgetEverything()
    }

    override fun close() {
        released.countDown()
        relay.close()
        server.shutdownNow()
        http.close()
    }

    private fun waitUntilReachable() {
        InventoryCommandServiceGrpc.newBlockingStub(channel())
            .withWaitForReady()
            .withDeadlineAfter(20, TimeUnit.SECONDS)
            .batchReserveStock(BatchReserveStockRequest.getDefaultInstance())
    }

    private fun nextOutcome(request: BatchReserveStockRequest): CalleeOutcome = synchronized(planned) {
        if (planned.size > 1) planned.removeFirst() else planned.firstOrNull()
    } ?: CalleeOutcome.Reserved(request.itemsList.associate { it.productId to "rsv-${it.productId}-${request.requestKey.take(8)}" })

    private fun answer(observer: StreamObserver<BatchReserveStockResponse>, outcome: CalleeOutcome) {
        when (outcome) {
            is CalleeOutcome.Reserved -> respond(observer) { reserved = reservedOf(outcome.reservationIds) }
            is CalleeOutcome.Refused -> refuse(observer, outcome.refusal)
            CalleeOutcome.Failed -> fail(observer, Status.INTERNAL, "S001")
            CalleeOutcome.TemporarilyUnavailable -> fail(observer, Status.INTERNAL, "UNAVAILABLE")
            CalleeOutcome.NoContent -> respond(observer) {}
            CalleeOutcome.ConnectionLost -> relay.cut()
            CalleeOutcome.NoAnswer -> released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
            is CalleeOutcome.After -> {
                outcome.action()
                answer(observer, outcome.outcome)
            }
            is CalleeOutcome.Confirmed, CalleeOutcome.Done -> error("예약의 답이 아니다: $outcome")
        }
    }

    private fun refuse(observer: StreamObserver<BatchReserveStockResponse>, refusal: Refusal) = when (refusal) {
        Refusal.SOLD_OUT -> respond(observer) { soldOut = BatchReserveStockResponse.SoldOut.getDefaultInstance() }
        Refusal.BUSY -> respond(observer) { busy = BatchReserveStockResponse.Busy.getDefaultInstance() }
        Refusal.BUDGET_EXCEEDED -> respond(observer) { budgetExceeded = BatchReserveStockResponse.BudgetExceeded.getDefaultInstance() }
        Refusal.REQUEST_KEY_REUSED -> respond(observer) { keyConflict = BatchReserveStockResponse.KeyConflict.getDefaultInstance() }
        Refusal.INVALID_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_REQUEST ->
            fail(observer, Status.INVALID_ARGUMENT, refusal.code)
        Refusal.INVENTORY_NOT_FOUND -> fail(observer, Status.NOT_FOUND, refusal.code)
        Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> fail(observer, Status.INTERNAL, refusal.code)
        Refusal.CALLER_NOT_TRUSTED -> observer.onError(Status.UNAUTHENTICATED.asRuntimeException())
        Refusal.MISSING_INCREASE_KEY, Refusal.PAYMENT_NOT_FOUND, Refusal.PAYMENT_IN_PROGRESS, Refusal.PAYMENT_NOT_CANCELLABLE ->
            error("예약의 거절이 아니다: $refusal")
    }

    private fun respond(
        observer: StreamObserver<BatchReserveStockResponse>,
        outcome: BatchReserveStockResponse.Builder.() -> Unit
    ) {
        observer.onNext(BatchReserveStockResponse.newBuilder().apply(outcome).build())
        observer.onCompleted()
    }

    private fun fail(observer: StreamObserver<BatchReserveStockResponse>, status: Status, errorCode: String) =
        observer.onError(status.asRuntimeException(Metadata().apply { put(GrpcErrorTrailers.ERROR_CODE, errorCode) }))

    private fun reservedOf(reservationIds: Map<Long, String>): BatchReserveStockResponse.Reserved =
        BatchReserveStockResponse.Reserved.newBuilder()
            .addAllReservations(
                reservationIds.map { (productId, reservationId) ->
                    BatchReserveStockResponse.Reservation.newBuilder().setProductId(productId).setReservationId(reservationId).build()
                }
            )
            .build()

    private inner class ReserveService : InventoryCommandServiceGrpc.InventoryCommandServiceImplBase() {
        override fun batchReserveStock(request: BatchReserveStockRequest, observer: StreamObserver<BatchReserveStockResponse>) {
            requests.add(
                ReceivedCommand(
                    CommandKind.RESERVE,
                    items = request.itemsList.map { it.productId to it.quantity },
                    requestKey = request.requestKey,
                    budget = Context.current().deadline?.let {
                        Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS)) - PRODUCT_RESPONSE_MARGIN
                    },
                    internalToken = INTERNAL_TOKEN.get()
                )
            )
            answer(observer, nextOutcome(request))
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
        val PRODUCT_RESPONSE_MARGIN: Duration = Duration.ofSeconds(1)
        val INTERNAL_TOKEN: Context.Key<String> = Context.key("internal-token")
        val INTERNAL_TOKEN_HEADER: Metadata.Key<String> = Metadata.Key.of("x-internal-token", Metadata.ASCII_STRING_MARSHALLER)
    }
}
