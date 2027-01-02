package com.hoppingmall.order.port

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class CuttableRelay(@Volatile var targetPort: Int) : AutoCloseable {

    private val connections = CopyOnWriteArrayList<Socket>()
    private var listening: Listening? = Listening(0)

    val port: Int = listening!!.port

    fun open() {
        if (listening == null) listening = Listening(port)
    }

    fun cut() {
        val cut = connections.toList()
        connections.removeAll(cut)
        cut.forEach { it.close() }
    }

    override fun close() {
        val ended = listening?.end() ?: true
        listening = null
        cut()
        check(ended) { "중계가 연결 받기를 끝내지 않아 포트 ${port}가 아직 열려 있다" }
    }

    private inner class Listening(port: Int) {
        private val listener = ServerSocket(port, 0, LOOPBACK)
        private val acceptor = thread(isDaemon = true) { runCatching { while (true) accept(listener.accept()) } }

        val port: Int = listener.localPort

        fun end(): Boolean {
            listener.close()
            acceptor.join(ACCEPTOR_END_LIMIT_MS)
            return !acceptor.isAlive
        }
    }

    private fun accept(caller: Socket) {
        val callee = Socket()
        connections.addAll(listOf(caller, callee))
        thread(isDaemon = true) { relay(caller, callee) }
    }

    private fun relay(caller: Socket, callee: Socket) {
        runCatching { callee.connect(InetSocketAddress(LOOPBACK, targetPort), CONNECT_LIMIT_MS) }.onFailure {
            caller.close()
            callee.close()
            return
        }
        pump(caller, callee)
        pump(callee, caller)
    }

    private fun pump(from: Socket, to: Socket) {
        thread(isDaemon = true) {
            runCatching { from.getInputStream().transferTo(to.getOutputStream()) }
            from.close()
            to.close()
        }
    }

    private companion object {
        const val ACCEPTOR_END_LIMIT_MS = 10_000L
        const val CONNECT_LIMIT_MS = 2_000
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}
