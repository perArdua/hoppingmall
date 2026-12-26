package com.hoppingmall.common.grpc

import java.net.InetAddress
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

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val accepted = runCatching { listener.accept() }.getOrNull() ?: break
                connections.add(Connection(accepted, Socket(LOOPBACK, targetPort)))
            }
        }
    }

    fun stopForwardingOpenConnections() {
        connections.forEach { it.forwarding.set(false) }
    }

    override fun close() {
        listener.close()
        connections.forEach { it.reset() }
    }

    private class Connection(private val client: Socket, private val server: Socket) {
        val forwarding = AtomicBoolean(true)

        init {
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
    }
}
