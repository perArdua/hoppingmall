package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsResponse
import com.hoppingmall.product.grpc.BatchCancelReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelReservationsResponse
import com.hoppingmall.product.grpc.BatchConfirmReservationsRequest
import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.IncreaseStockResponse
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GrpcCommandCallee(private val channel: () -> Channel) : CommandCallee, AutoCloseable {

    private val requests = CopyOnWriteArrayList<ReceivedCommand>()
    private val planned = ConcurrentHashMap<CommandKind, ArrayDeque<CalleeOutcome>>()
    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        .addService(CommandService())
        .intercept(TokenReader())
        .build()
        .start()
    private val relay = CuttableRelay(server.port)

    @Volatile
    private var released = CountDownLatch(1)

    val grpcAddress: String = "static://127.0.0.1:${relay.port}"

    override val received: List<ReceivedCommand>
        get() = requests.toList()

    override fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome) {
        planned[kind] = ArrayDeque(outcomes.toList())
    }

    override fun refusesConnections() {
        relay.close()
    }

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        planned.clear()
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
        InventoryCommandServiceGrpc.newBlockingStub(channel())
            .withWaitForReady()
            .withDeadlineAfter(20, TimeUnit.SECONDS)
            .batchReserveStock(BatchReserveStockRequest.getDefaultInstance())
    }

    private fun nextOutcome(kind: CommandKind): CalleeOutcome? {
        val outcomes = planned[kind] ?: return null
        return synchronized(outcomes) { if (outcomes.size > 1) outcomes.removeFirst() else outcomes.first() }
    }

    private fun <T> take(command: ReceivedCommand, observer: StreamObserver<T>, usual: CalleeOutcome, valueOf: (CalleeOutcome) -> T?) {
        requests.add(command.copy(internalToken = INTERNAL_TOKEN.get()))
        answer(observer, nextOutcome(command.kind) ?: usual, valueOf)
    }

    private fun <T> answer(observer: StreamObserver<T>, outcome: CalleeOutcome, valueOf: (CalleeOutcome) -> T?) {
        val value = valueOf(outcome)
        if (value != null) {
            observer.onNext(value)
            observer.onCompleted()
            return
        }
        when (outcome) {
            is CalleeOutcome.Refused -> refuse(observer, outcome.refusal)
            CalleeOutcome.Failed -> fail(observer, Status.INTERNAL, "S001")
            CalleeOutcome.TemporarilyUnavailable -> fail(observer, Status.INTERNAL, "UNAVAILABLE")
            CalleeOutcome.ConnectionLost -> relay.cut()
            CalleeOutcome.NoAnswer -> released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
            is CalleeOutcome.After -> {
                outcome.action()
                answer(observer, outcome.outcome, valueOf)
            }
            is CalleeOutcome.Reserved, is CalleeOutcome.Confirmed, CalleeOutcome.Done, CalleeOutcome.NoContent ->
                error("이 명령의 답이 아니다: $outcome")
        }
    }

    private fun refuse(observer: StreamObserver<*>, refusal: Refusal) = when (refusal) {
        Refusal.BUSY -> fail(observer, Status.ABORTED, refusal.code)
        Refusal.INVALID_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_REQUEST, Refusal.MISSING_INCREASE_KEY ->
            fail(observer, Status.INVALID_ARGUMENT, refusal.code)
        Refusal.INVENTORY_NOT_FOUND -> fail(observer, Status.NOT_FOUND, refusal.code)
        Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE -> fail(observer, Status.INTERNAL, refusal.code)
        Refusal.CALLER_NOT_TRUSTED -> observer.onError(Status.UNAUTHENTICATED.asRuntimeException())
        Refusal.SOLD_OUT, Refusal.BUDGET_EXCEEDED, Refusal.REQUEST_KEY_REUSED,
        Refusal.PAYMENT_NOT_FOUND, Refusal.PAYMENT_IN_PROGRESS, Refusal.PAYMENT_NOT_CANCELLABLE ->
            error("이 명령의 거절이 아니다: $refusal")
    }

    private fun fail(observer: StreamObserver<*>, status: Status, errorCode: String) =
        observer.onError(status.asRuntimeException(Metadata().apply { put(GrpcErrorTrailers.ERROR_CODE, errorCode) }))

    private fun reserveValue(outcome: CalleeOutcome): BatchReserveStockResponse? {
        val answer = BatchReserveStockResponse.newBuilder()
        return when (outcome) {
            is CalleeOutcome.Reserved -> answer.setReserved(reservedOf(outcome.reservationIds))
            CalleeOutcome.NoContent -> answer
            is CalleeOutcome.Refused -> when (outcome.refusal) {
                Refusal.SOLD_OUT -> answer.setSoldOut(BatchReserveStockResponse.SoldOut.getDefaultInstance())
                Refusal.BUSY -> answer.setBusy(BatchReserveStockResponse.Busy.getDefaultInstance())
                Refusal.BUDGET_EXCEEDED -> answer.setBudgetExceeded(BatchReserveStockResponse.BudgetExceeded.getDefaultInstance())
                Refusal.REQUEST_KEY_REUSED -> answer.setKeyConflict(BatchReserveStockResponse.KeyConflict.getDefaultInstance())
                else -> null
            }
            else -> null
        }?.build()
    }

    private fun confirmValue(outcome: CalleeOutcome): BatchConfirmReservationsResponse? {
        val answer = BatchConfirmReservationsResponse.newBuilder()
        return when (outcome) {
            is CalleeOutcome.Confirmed ->
                if (outcome.confirmed) answer.setConfirmed(BatchConfirmReservationsResponse.Confirmed.getDefaultInstance())
                else answer.setNotConfirmable(BatchConfirmReservationsResponse.NotConfirmable.getDefaultInstance())
            CalleeOutcome.NoContent -> answer
            else -> null
        }?.build()
    }

    private fun cancelValue(outcome: CalleeOutcome): BatchCancelReservationsResponse? {
        val answer = BatchCancelReservationsResponse.newBuilder()
        return when (outcome) {
            CalleeOutcome.Done -> answer.setDone(BatchCancelReservationsResponse.Done.getDefaultInstance())
            CalleeOutcome.Refused(Refusal.BUSY) -> answer.setBusy(BatchCancelReservationsResponse.Busy.getDefaultInstance())
            CalleeOutcome.NoContent -> answer
            else -> null
        }?.build()
    }

    private fun cancelConfirmedValue(outcome: CalleeOutcome): BatchCancelConfirmedReservationsResponse? {
        val answer = BatchCancelConfirmedReservationsResponse.newBuilder()
        return when (outcome) {
            CalleeOutcome.Done -> answer.setDone(BatchCancelConfirmedReservationsResponse.Done.getDefaultInstance())
            CalleeOutcome.Refused(Refusal.BUSY) ->
                answer.setBusy(BatchCancelConfirmedReservationsResponse.Busy.getDefaultInstance())
            CalleeOutcome.NoContent -> answer
            else -> null
        }?.build()
    }

    private fun reservedOf(reservationIds: Map<Long, String>): BatchReserveStockResponse.Reserved =
        BatchReserveStockResponse.Reserved.newBuilder()
            .addAllReservations(
                reservationIds.map { (productId, reservationId) ->
                    BatchReserveStockResponse.Reservation.newBuilder().setProductId(productId).setReservationId(reservationId).build()
                }
            )
            .build()

    private inner class CommandService : InventoryCommandServiceGrpc.InventoryCommandServiceImplBase() {
        override fun batchReserveStock(request: BatchReserveStockRequest, observer: StreamObserver<BatchReserveStockResponse>) {
            val command = ReceivedCommand(
                CommandKind.RESERVE,
                items = request.itemsList.map { it.productId to it.quantity },
                requestKey = request.requestKey,
                budget = Context.current().deadline?.let {
                    Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS)) - PRODUCT_RESPONSE_MARGIN
                }
            )
            val usual = CalleeOutcome.Reserved(
                request.itemsList.associate { it.productId to "rsv-${it.productId}-${request.requestKey.take(8)}" }
            )
            take(command, observer, usual, ::reserveValue)
        }

        override fun batchConfirmReservations(
            request: BatchConfirmReservationsRequest,
            observer: StreamObserver<BatchConfirmReservationsResponse>
        ) = take(
            ReceivedCommand(CommandKind.CONFIRM, reservationIds = request.reservationIdsList.toList()),
            observer, CalleeOutcome.Confirmed(true), ::confirmValue
        )

        override fun batchCancelReservations(
            request: BatchCancelReservationsRequest,
            observer: StreamObserver<BatchCancelReservationsResponse>
        ) = take(
            ReceivedCommand(CommandKind.CANCEL, reservationIds = request.reservationIdsList.toList()),
            observer, CalleeOutcome.Done, ::cancelValue
        )

        override fun batchCancelConfirmedReservations(
            request: BatchCancelConfirmedReservationsRequest,
            observer: StreamObserver<BatchCancelConfirmedReservationsResponse>
        ) = take(
            ReceivedCommand(CommandKind.CANCEL_CONFIRMED, reservationIds = request.reservationIdsList.toList()),
            observer, CalleeOutcome.Done, ::cancelConfirmedValue
        )

        override fun increaseStock(request: IncreaseStockRequest, observer: StreamObserver<IncreaseStockResponse>) = take(
            ReceivedCommand(
                CommandKind.INCREASE, items = listOf(request.productId to request.quantity), requestKey = request.requestKey
            ),
            observer, CalleeOutcome.Done
        ) { outcome -> if (outcome == CalleeOutcome.Done) IncreaseStockResponse.getDefaultInstance() else null }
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
