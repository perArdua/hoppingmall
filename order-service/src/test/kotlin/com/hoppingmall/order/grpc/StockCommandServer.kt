package com.hoppingmall.order.grpc

import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsResponse
import com.hoppingmall.product.grpc.BatchCancelReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelReservationsResponse
import com.hoppingmall.product.grpc.BatchConfirmReservationsRequest
import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.IncreaseStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.grpc.Context
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class StockCommandServer : InventoryCommandServiceGrpc.InventoryCommandServiceImplBase(), AutoCloseable {

    val received = CopyOnWriteArrayList<Any>()

    val timeLeft = CopyOnWriteArrayList<Duration>()

    @Volatile
    private var answer: Any = IncreaseStockResponse.getDefaultInstance()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0)).addService(this).build().start()
    private val channel: ManagedChannel = NettyChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()

    val port: Int = server.port
    val stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub = InventoryCommandServiceGrpc.newBlockingStub(channel)

    fun answers(messageOrFailure: Any) {
        received.clear()
        timeLeft.clear()
        answer = messageOrFailure
    }

    override fun batchConfirmReservations(
        request: BatchConfirmReservationsRequest,
        observer: StreamObserver<BatchConfirmReservationsResponse>
    ) = take(request, observer)

    override fun batchCancelReservations(
        request: BatchCancelReservationsRequest,
        observer: StreamObserver<BatchCancelReservationsResponse>
    ) = take(request, observer)

    override fun batchCancelConfirmedReservations(
        request: BatchCancelConfirmedReservationsRequest,
        observer: StreamObserver<BatchCancelConfirmedReservationsResponse>
    ) = take(request, observer)

    override fun increaseStock(request: IncreaseStockRequest, observer: StreamObserver<IncreaseStockResponse>) = take(request, observer)

    @Suppress("UNCHECKED_CAST")
    private fun <T> take(request: Any, observer: StreamObserver<T>) {
        Context.current().deadline?.let { timeLeft.add(Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS))) }
        received.add(request)
        when (val next = answer) {
            is Throwable -> observer.onError(next)
            else -> {
                observer.onNext(next as T)
                observer.onCompleted()
            }
        }
    }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
    }
}
