package com.hoppingmall.order.port

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.BatchReserveStockRequest
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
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

class ReserveAnswerServer : InventoryCommandServiceGrpc.InventoryCommandServiceImplBase(), AutoCloseable {

    val received = CopyOnWriteArrayList<BatchReserveStockRequest>()
    val timeLeft = CopyOnWriteArrayList<Duration>()

    @Volatile
    private var answers: List<(StreamObserver<BatchReserveStockResponse>) -> Unit> = emptyList()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0)).addService(this).build().start()
    private val channel: ManagedChannel = NettyChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()

    val port: Int = server.port
    val stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub = InventoryCommandServiceGrpc.newBlockingStub(channel)

    fun answers(vararg answers: (StreamObserver<BatchReserveStockResponse>) -> Unit) {
        received.clear()
        timeLeft.clear()
        this.answers = answers.toList()
    }

    override fun batchReserveStock(request: BatchReserveStockRequest, observer: StreamObserver<BatchReserveStockResponse>) {
        Context.current().deadline?.let { timeLeft.add(Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS))) }
        received.add(request)
        answers[(received.size - 1).coerceAtMost(answers.lastIndex)](observer)
    }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    companion object {
        fun outcome(build: BatchReserveStockResponse.Builder.() -> Unit): (StreamObserver<BatchReserveStockResponse>) -> Unit = {
            it.onNext(BatchReserveStockResponse.newBuilder().apply(build).build())
            it.onCompleted()
        }

        fun reserved(vararg reservationIds: Pair<Long, String>) = outcome {
            reservedBuilder.addAllReservations(
                reservationIds.map { (productId, reservationId) ->
                    BatchReserveStockResponse.Reservation.newBuilder().setProductId(productId).setReservationId(reservationId).build()
                }
            )
        }

        fun soldOut() = outcome { soldOut = BatchReserveStockResponse.SoldOut.getDefaultInstance() }

        fun busy() = outcome { busy = BatchReserveStockResponse.Busy.getDefaultInstance() }

        fun budgetExceeded() = outcome { budgetExceeded = BatchReserveStockResponse.BudgetExceeded.getDefaultInstance() }

        fun keyConflict() = outcome { keyConflict = BatchReserveStockResponse.KeyConflict.getDefaultInstance() }

        fun failure(code: Status.Code, errorCode: String? = null): (StreamObserver<BatchReserveStockResponse>) -> Unit = {
            val trailers = Metadata()
            if (errorCode != null) trailers.put(GrpcErrorTrailers.ERROR_CODE, errorCode)
            it.onError(code.toStatus().asRuntimeException(trailers))
        }
    }
}
