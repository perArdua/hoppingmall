package com.hoppingmall.settlement.port

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class TcpRelay(@Volatile var targetPort: Int) : AutoCloseable {

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val listener = ServerSocket(0, 50, loopback)
    private val executor = Executors.newCachedThreadPool()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val accepted = AtomicInteger()

    val port: Int = listener.localPort

    init {
        executor.execute { untilClosed { while (true) relay(listener.accept()) } }
    }

    fun connectionsAccepted(): Int = accepted.get()

    fun dropConnections() {
        sockets.forEach { it.close() }
        sockets.clear()
    }

    override fun close() {
        listener.close()
        dropConnections()
        executor.shutdownNow()
    }

    private fun relay(caller: Socket) {
        val callee = Socket(loopback, targetPort)
        sockets.add(caller)
        sockets.add(callee)
        accepted.incrementAndGet()
        executor.execute { pump(caller, callee) }
        executor.execute { pump(callee, caller) }
    }

    private fun pump(from: Socket, to: Socket) {
        untilClosed { copy(from.getInputStream(), to.getOutputStream()) }
        from.close()
        to.close()
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun untilClosed(work: () -> Unit) {
        try {
            work()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val BUFFER_BYTES = 8192
    }
}
