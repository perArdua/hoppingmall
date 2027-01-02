package com.hoppingmall.common.grpc

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class VanishingPeerRelay(private val targetPort: Int) : AutoCloseable {

    private val listener = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
    private val connections = CopyOnWriteArrayList<Connection>()

    val port: Int = listener.localPort

    val acceptedConnections: Int
        get() = connections.size

    private val acceptor = thread(isDaemon = true) { runCatching { while (true) accept(listener.accept()) } }

    fun stopForwardingOpenConnections() {
        connections.forEach { it.forwarding.set(false) }
    }

    override fun close() {
        listener.close()
        acceptor.join(ACCEPTOR_END_LIMIT_MS)
        connections.forEach { it.reset() }
        check(!acceptor.isAlive) { "중계가 연결 받기를 끝내지 않아 포트 ${port}가 아직 열려 있다" }
    }

    private fun accept(client: Socket) {
        val connection = Connection(client, Socket())
        connections.add(connection)
        thread(isDaemon = true) { connection.forwardTo(targetPort) }
    }

    private class Connection(private val client: Socket, private val server: Socket) {
        val forwarding = AtomicBoolean(true)

        fun forwardTo(port: Int) {
            runCatching { server.connect(InetSocketAddress(LOOPBACK, port), CONNECT_LIMIT_MS) }.onFailure {
                reset()
                return
            }
            forward(client, server)
            forward(server, client)
        }

        private fun forward(from: Socket, to: Socket) = thread(isDaemon = true) {
            runCatching {
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = from.getInputStream().read(buffer)
                    if (read < 0) break
                    if (forwarding.get()) to.getOutputStream().write(buffer, 0, read)
                }
                if (forwarding.get()) to.shutdownOutput()
            }
        }

        fun reset() {
            listOf(client, server).forEach { socket ->
                runCatching { socket.setSoLinger(true, 0) }
                runCatching { socket.close() }
            }
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val BUFFER_SIZE = 8192
        const val ACCEPTOR_END_LIMIT_MS = 10_000L
        const val CONNECT_LIMIT_MS = 2_000
    }
}
