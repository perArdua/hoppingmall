package com.hoppingmall.payment.port

import com.hoppingmall.product.grpc.ApplyRefundRequest
import com.hoppingmall.product.grpc.ApplyRefundResponse
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.IncreaseStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import com.hoppingmall.product.grpc.ProductStatisticsCommandServiceGrpc
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ProductCommandServer(private val handle: (ReceivedCommand) -> Unit = {}) : AutoCloseable {

    val increases = CopyOnWriteArrayList<IncreaseStockRequest>()
    val refunds = CopyOnWriteArrayList<ApplyRefundRequest>()
    val timeLeft = CopyOnWriteArrayList<Duration>()

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress(LOOPBACK, 0))
        .addService(InventoryService())
        .addService(StatisticsService())
        .intercept(TokenReader())
        .build()
        .start()

    val port: Int = server.port

    private val channel: ManagedChannel by lazy { NettyChannelBuilder.forAddress(LOOPBACK, port).usePlaintext().build() }

    val inventoryStub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub
        get() = InventoryCommandServiceGrpc.newBlockingStub(channel)

    val statisticsStub: ProductStatisticsCommandServiceGrpc.ProductStatisticsCommandServiceBlockingStub
        get() = ProductStatisticsCommandServiceGrpc.newBlockingStub(channel)

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    private fun <T> answer(observer: StreamObserver<T>, command: ReceivedCommand, done: T) {
        Context.current().deadline?.let { timeLeft.add(Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS))) }
        try {
            handle(command.copy(internalToken = INTERNAL_TOKEN.get()))
        } catch (e: StatusRuntimeException) {
            observer.onError(e)
            return
        }
        runCatching {
            observer.onNext(done)
            observer.onCompleted()
        }
    }

    private inner class InventoryService : InventoryCommandServiceGrpc.InventoryCommandServiceImplBase() {
        override fun increaseStock(request: IncreaseStockRequest, observer: StreamObserver<IncreaseStockResponse>) {
            increases.add(request)
            val command = ReceivedCommand(
                CommandKind.INCREASE_STOCK, request.productId, quantity = request.quantity.toLong(), requestKey = request.requestKey
            )
            answer(observer, command, IncreaseStockResponse.getDefaultInstance())
        }
    }

    private inner class StatisticsService : ProductStatisticsCommandServiceGrpc.ProductStatisticsCommandServiceImplBase() {
        override fun applyRefund(request: ApplyRefundRequest, observer: StreamObserver<ApplyRefundResponse>) {
            refunds.add(request)
            val command = ReceivedCommand(
                CommandKind.ADD_REFUND_STATS, request.productId, quantity = request.quantity,
                amount = request.amount.toBigDecimalOrNull(),
                productPrice = if (request.hasProductPrice()) request.productPrice.toBigDecimal() else null,
                requestKey = request.requestKey
            )
            answer(observer, command, ApplyRefundResponse.getDefaultInstance())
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
        const val LOOPBACK = "127.0.0.1"
        val INTERNAL_TOKEN: Context.Key<String> = Context.key("internal-token")
        val INTERNAL_TOKEN_HEADER: Metadata.Key<String> = Metadata.Key.of("x-internal-token", Metadata.ASCII_STRING_MARSHALLER)
    }
}
