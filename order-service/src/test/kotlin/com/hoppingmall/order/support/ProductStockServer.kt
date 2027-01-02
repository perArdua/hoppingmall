package com.hoppingmall.order.support

import com.hoppingmall.common.grpc.GrpcErrorTrailers
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelConfirmedReservationsResponse
import com.hoppingmall.product.grpc.BatchCancelReservationsRequest
import com.hoppingmall.product.grpc.BatchCancelReservationsResponse
import com.hoppingmall.product.grpc.BatchConfirmReservationsRequest
import com.hoppingmall.product.grpc.BatchConfirmReservationsResponse
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.IncreaseStockResponse
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProductStockServer {

    enum class Answer { APPLY, REFUSE, NOT_CONFIRMED, APPLY_AND_LOSE_ANSWER, APPLY_AND_FAIL, NOT_IMPLEMENTED }

    class HeldRequest internal constructor(internal val beforeApply: Boolean) {
        private val arrived = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun awaitArrival() {
            check(arrived.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) { "붙잡을 재고 요청이 오지 않았다" }
        }

        fun release() = released.countDown()

        internal fun hold() {
            arrived.countDown()
            runCatching { released.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS) }
        }
    }

    private data class Reservation(val productId: Long, val quantity: Int, var status: String)

    private val address: InetSocketAddress = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        .use { InetSocketAddress(InetAddress.getLoopbackAddress(), it.localPort) }

    private val plannedAnswers = ConcurrentLinkedQueue<Answer>()
    private val plannedHolds = ConcurrentLinkedQueue<HeldRequest>()
    private val heldRequests = CopyOnWriteArrayList<HeldRequest>()
    private val stocks = mutableMapOf<Long, Int>()
    private val reservations = mutableMapOf<String, Reservation>()
    private val appliedKeys = mutableSetOf<String>()
    private val lostAnswers = CopyOnWriteArrayList<CountDownLatch>()

    private val channel: ManagedChannel by lazy {
        NettyChannelBuilder.forAddress(address.address.hostAddress, address.port).usePlaintext().build()
    }

    private var server: Server? = null
    private var executor: ExecutorService? = null

    @Volatile
    var defaultAnswer: Answer = Answer.APPLY

    val received = CopyOnWriteArrayList<String>()

    val stub: InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub by lazy {
        InventoryCommandServiceGrpc.newBlockingStub(channel)
    }

    fun start() {
        if (server != null) return
        val threads = Executors.newCachedThreadPool()
        server = NettyServerBuilder.forAddress(address).executor(threads).addService(InventoryService()).build().start()
        executor = threads
        connect()
    }

    fun stop() {
        releaseLostAnswers()
        server?.shutdownNow()?.awaitTermination(STOP_LIMIT_SECONDS, TimeUnit.SECONDS)
        executor?.shutdownNow()
        server = null
        executor = null
    }

    @Synchronized
    fun reset() {
        releaseLostAnswers()
        plannedAnswers.clear()
        plannedHolds.clear()
        defaultAnswer = Answer.APPLY
        stocks.clear()
        reservations.clear()
        appliedKeys.clear()
        received.clear()
    }

    fun answerNext(vararg answers: Answer) {
        plannedAnswers.addAll(answers)
    }

    fun holdNextRequest(): HeldRequest = planHold(beforeApply = true)

    fun holdNextAnswer(): HeldRequest = planHold(beforeApply = false)

    private fun planHold(beforeApply: Boolean): HeldRequest =
        HeldRequest(beforeApply).also {
            heldRequests.add(it)
            plannedHolds.add(it)
        }

    @Synchronized
    fun putStock(productId: Long, quantity: Int) {
        stocks[productId] = quantity
    }

    @Synchronized
    fun putReservation(reservationId: String, productId: Long, quantity: Int, status: String) {
        reservations[reservationId] = Reservation(productId, quantity, status)
    }

    @Synchronized
    fun stock(productId: Long): Int = stocks.getValue(productId)

    @Synchronized
    fun reservationStatus(reservationId: String): String = reservations.getValue(reservationId).status

    fun increaseAsPaymentService(productId: Long, quantity: Int, requestKey: String) {
        stub.withDeadlineAfter(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS).increaseStock(
            IncreaseStockRequest.newBuilder().setProductId(productId).setQuantity(quantity).setRequestKey(requestKey).build()
        )
    }

    private fun connect() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CONNECT_LIMIT_SECONDS)
        while (channel.getState(true) != ConnectivityState.READY) {
            check(System.nanoTime() < deadline) { "재고 서버에 연결하지 못했다" }
            channel.resetConnectBackoff()
            Thread.sleep(CONNECT_CHECK_MS)
        }
    }

    private fun <T> handle(command: String, observer: StreamObserver<T>, notConfirmed: T, apply: () -> T) {
        received.add(command)
        val held = plannedHolds.poll()
        if (held?.beforeApply == true) held.hold()
        when (plannedAnswers.poll() ?: defaultAnswer) {
            Answer.APPLY -> {
                val applied = applyAlone(apply)
                if (held?.beforeApply == false) held.hold()
                answer(observer, applied)
            }
            Answer.NOT_CONFIRMED -> {
                if (held?.beforeApply == false) held.hold()
                answer(observer, notConfirmed)
            }
            Answer.REFUSE -> fail(observer)
            Answer.NOT_IMPLEMENTED -> observer.onError(Status.UNIMPLEMENTED.asRuntimeException())
            Answer.APPLY_AND_FAIL -> {
                applyAlone(apply)
                fail(observer)
            }
            Answer.APPLY_AND_LOSE_ANSWER -> {
                applyAlone(apply)
                val lost = CountDownLatch(1).also { lostAnswers.add(it) }
                runCatching { lost.await(LOST_ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS) }
                observer.onError(Status.UNAVAILABLE.asRuntimeException())
            }
        }
    }

    @Synchronized
    private fun <T> applyAlone(apply: () -> T): T = apply()

    private fun confirm(reservationIds: List<String>): BatchConfirmReservationsResponse {
        val held = reservationIds.map { reservations[it] }
        val confirmed = held.all { it != null && (it.status in CANCELLABLE || it.status == "CONFIRMED") }
        if (confirmed) held.forEach { it!!.status = "CONFIRMED" }
        return if (confirmed) CONFIRMED else NOT_CONFIRMABLE
    }

    private fun cancel(reservationIds: List<String>, statuses: Set<String>) {
        reservationIds.distinct().mapNotNull { reservations[it] }.filter { it.status in statuses }.forEach {
            it.status = "CANCELLED"
            stocks[it.productId] = stocks.getValue(it.productId) + it.quantity
        }
    }

    private fun increase(productId: Long, quantity: Int, requestKey: String) {
        if (appliedKeys.add(requestKey)) stocks[productId] = stocks.getValue(productId) + quantity
    }

    private fun <T> answer(observer: StreamObserver<T>, message: T) {
        observer.onNext(message)
        observer.onCompleted()
    }

    private fun fail(observer: StreamObserver<*>) =
        observer.onError(Status.INTERNAL.asRuntimeException(Metadata().apply { put(GrpcErrorTrailers.ERROR_CODE, "S001") }))

    private fun listed(reservationIds: List<String>): String = reservationIds.joinToString(",", "[", "]") { "\"$it\"" }

    private fun releaseLostAnswers() {
        lostAnswers.forEach { it.countDown() }
        lostAnswers.clear()
        heldRequests.forEach { it.release() }
        heldRequests.clear()
    }

    private inner class InventoryService : InventoryCommandServiceGrpc.InventoryCommandServiceImplBase() {
        override fun batchConfirmReservations(
            request: BatchConfirmReservationsRequest,
            observer: StreamObserver<BatchConfirmReservationsResponse>
        ) {
            val ids = request.reservationIdsList.toList()
            handle("/reservations/batch-confirm ${listed(ids)}", observer, NOT_CONFIRMABLE) { confirm(ids) }
        }

        override fun batchCancelReservations(
            request: BatchCancelReservationsRequest,
            observer: StreamObserver<BatchCancelReservationsResponse>
        ) {
            val ids = request.reservationIdsList.toList()
            handle("/reservations/batch-cancel ${listed(ids)}", observer, CANCELLED) {
                cancel(ids, CANCELLABLE)
                CANCELLED
            }
        }

        override fun batchCancelConfirmedReservations(
            request: BatchCancelConfirmedReservationsRequest,
            observer: StreamObserver<BatchCancelConfirmedReservationsResponse>
        ) {
            val ids = request.reservationIdsList.toList()
            handle("/reservations/batch-cancel-confirmed ${listed(ids)}", observer, CONFIRMED_CANCELLED) {
                cancel(ids, setOf("CONFIRMED"))
                CONFIRMED_CANCELLED
            }
        }

        override fun increaseStock(request: IncreaseStockRequest, observer: StreamObserver<IncreaseStockResponse>) {
            val command = "/${request.productId}/increase quantity=${request.quantity} key=${request.requestKey}"
            handle(command, observer, IncreaseStockResponse.getDefaultInstance()) {
                increase(request.productId, request.quantity, request.requestKey)
                IncreaseStockResponse.getDefaultInstance()
            }
        }
    }

    companion object {
        private const val LOST_ANSWER_LIMIT_SECONDS = 20L
        private const val HOLD_LIMIT_SECONDS = 20L
        private val CANCELLABLE = setOf("RESERVED", "CLAIMED")
        private const val STOP_LIMIT_SECONDS = 10L
        private const val CONNECT_LIMIT_SECONDS = 20L
        private const val CONNECT_CHECK_MS = 20L
        private val CONFIRMED = BatchConfirmReservationsResponse.newBuilder()
            .setConfirmed(BatchConfirmReservationsResponse.Confirmed.getDefaultInstance()).build()
        private val NOT_CONFIRMABLE = BatchConfirmReservationsResponse.newBuilder()
            .setNotConfirmable(BatchConfirmReservationsResponse.NotConfirmable.getDefaultInstance()).build()
        private val CANCELLED = BatchCancelReservationsResponse.newBuilder()
            .setDone(BatchCancelReservationsResponse.Done.getDefaultInstance()).build()
        private val CONFIRMED_CANCELLED = BatchCancelConfirmedReservationsResponse.newBuilder()
            .setDone(BatchCancelConfirmedReservationsResponse.Done.getDefaultInstance()).build()
    }
}
