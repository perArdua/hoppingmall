package com.hoppingmall.product.inventory.port

import io.grpc.Context
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import org.awaitility.Awaitility.await
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

typealias GrpcReply = (ServerCall<ByteArray, ByteArray>) -> Unit

class GrpcQueryCallee(method: MethodDescriptor<*, *>) : QueryCallee, AutoCloseable {

    private val received = CopyOnWriteArrayList<ReceivedCall>()
    private val definition = rawDefinition(method)

    @Volatile
    private var server = startServer()

    private val relay = TcpRelay(server.port)

    @Volatile
    private var reply: GrpcReply = {}

    @Volatile
    var reachable = true
        private set

    val port: Int = relay.port

    val address: String = "static://$LOOPBACK:$port"

    val calls: List<ReceivedCall>
        get() = received.toList()

    fun repliesWith(newReply: GrpcReply) {
        reply = newReply
    }

    fun answers(message: ByteArray) = repliesWith(answering(message))

    fun answersStatus(status: Status) = repliesWith(ending(status))

    fun breaksOffWhileAnswering(message: ByteArray) {
        reply = {
            relay.dropConnectionsAfterNextAnswerBytes()
            it.sendHeaders(Metadata())
            it.sendMessage(message)
        }
    }

    fun closesIdleConnection() = waitingForNewConnection { relay.dropConnections() }

    fun restartsGracefully() = waitingForNewConnection {
        val old = server
        server = startServer()
        relay.targetPort = server.port
        old.shutdown()
    }

    override fun answersAbsent() = answersStatus(Status.NOT_FOUND.withDescription("stub"))

    override fun answersRequestInvalid() = answersStatus(Status.INVALID_ARGUMENT.withDescription("reservation_ids must not exceed 500: 501"))

    override fun answersCallerNotTrusted() =
        answersStatus(Status.UNAUTHENTICATED.withDescription("Invalid internal token"))

    override fun answersInternalError() = answersStatus(Status.UNKNOWN)

    override fun answersTemporarilyUnavailable() = answersStatus(Status.UNAVAILABLE.withDescription("temporarily unavailable"))

    override fun refusesConnection() {
        reachable = false
    }

    override fun closesConnectionWithoutAnswering() {
        reply = { relay.dropConnections() }
    }

    override fun neverAnswers() {
        reply = {}
    }

    override fun sendsUndecodableBytes() = answers(byteArrayOf(0x0A, 0x7F))

    override fun timesAsked(): Int = received.size

    override fun internalTokensReceived(): List<String?> = received.map { it.header("x-internal-token") }

    override fun forgetEverything() {
        reachable = true
        reply = {}
        received.clear()
    }

    override fun close() {
        relay.close()
        server.shutdownNow()
    }

    private fun waitingForNewConnection(breakConnection: () -> Unit) {
        val before = relay.connectionsAccepted()
        breakConnection()
        await().atMost(Duration.ofSeconds(10)).until { relay.connectionsAccepted() > before }
    }

    private fun startServer(): Server =
        NettyServerBuilder.forAddress(InetSocketAddress(LOOPBACK, 0)).addService(definition).build().start()

    private fun rawDefinition(method: MethodDescriptor<*, *>): ServerServiceDefinition {
        val handler = ServerCallHandler<ByteArray, ByteArray> { call, headers ->
            val timeLeft = Context.current().deadline?.let { Duration.ofMillis(it.timeRemaining(TimeUnit.MILLISECONDS)) }
            call.request(1)
            object : ServerCall.Listener<ByteArray>() {
                override fun onMessage(message: ByteArray) {
                    received.add(ReceivedCall(message, headers, timeLeft))
                }

                override fun onHalfClose() = reply(call)
            }
        }
        return ServerServiceDefinition.builder(method.serviceName!!)
            .addMethod(method.toBuilder(RawBytes, RawBytes).setType(MethodDescriptor.MethodType.SERVER_STREAMING).build(), handler)
            .build()
    }

    class ReceivedCall(val message: ByteArray, private val headers: Metadata, val timeLeft: Duration?) {
        fun header(name: String): String? = headers.get(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER))
    }

    private object RawBytes : MethodDescriptor.Marshaller<ByteArray> {
        override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)

        override fun parse(stream: InputStream): ByteArray = stream.readBytes()
    }

    companion object {
        const val REFUSED_ADDRESS = "static://127.0.0.1:1"
        private const val LOOPBACK = "127.0.0.1"

        fun answering(message: ByteArray): GrpcReply = {
            it.sendHeaders(Metadata())
            it.sendMessage(message)
            it.close(Status.OK, Metadata())
        }

        fun ending(status: Status): GrpcReply = { it.close(status, Metadata()) }
    }
}
