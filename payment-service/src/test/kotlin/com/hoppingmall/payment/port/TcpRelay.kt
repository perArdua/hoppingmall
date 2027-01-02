package com.hoppingmall.payment.port

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TcpRelay(@Volatile var targetPort: Int, port: Int = 0) : AutoCloseable {

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val listener = ServerSocket(port, 50, loopback)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val accepted = AtomicInteger()
    private val dropAfterNextAnswerBytes = AtomicBoolean()

    val port: Int = listener.localPort

    private val acceptor = thread(isDaemon = true) { untilClosed { while (true) accept() } }

    fun connectionsAccepted(): Int = accepted.get()

    fun dropConnections() {
        sockets.forEach { it.close() }
    }

    fun dropConnectionsAfterNextAnswerBytes() = dropAfterNextAnswerBytes.set(true)

    override fun close() {
        listener.close()
        acceptor.join(ACCEPTOR_END_LIMIT_MS)
        dropConnections()
        check(!acceptor.isAlive) { "중계가 연결 받기를 끝내지 않아 포트 ${port}가 아직 열려 있다" }
    }

    private fun accept() {
        val caller = listener.accept()
        val callee = Socket()
        sockets.add(caller)
        sockets.add(callee)
        thread(isDaemon = true) { relay(caller, callee) }
    }

    private fun relay(caller: Socket, callee: Socket) {
        try {
            callee.connect(InetSocketAddress(loopback, targetPort), CONNECT_LIMIT_MS)
        } catch (_: IOException) {
            caller.close()
            callee.close()
            return
        }
        accepted.incrementAndGet()
        thread(isDaemon = true) { pump(caller, callee) {} }
        pump(callee, caller) { if (dropAfterNextAnswerBytes.getAndSet(false)) dropConnections() }
    }

    private fun pump(from: Socket, to: Socket, afterEachWrite: () -> Unit) {
        untilClosed { copy(from.getInputStream(), to.getOutputStream(), afterEachWrite) }
        from.close()
        to.close()
    }

    private fun copy(input: InputStream, output: OutputStream, afterEachWrite: () -> Unit) {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
            output.flush()
            afterEachWrite()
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
        private const val ACCEPTOR_END_LIMIT_MS = 10_000L
        private const val CONNECT_LIMIT_MS = 2_000
    }
}
