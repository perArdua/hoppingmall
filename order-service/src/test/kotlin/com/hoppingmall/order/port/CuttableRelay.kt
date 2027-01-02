package com.hoppingmall.order.port

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class CuttableRelay(@Volatile var targetPort: Int) : AutoCloseable {

    private val connections = CopyOnWriteArrayList<Socket>()
    private var listener: ServerSocket? = listen(0)

    val port: Int = listener!!.localPort

    fun open() {
        if (listener == null) listener = listen(port)
    }

    fun cut() {
        val cut = connections.toList()
        connections.removeAll(cut)
        cut.forEach { it.close() }
    }

    override fun close() {
        listener?.close()
        listener = null
        cut()
    }

    private fun listen(port: Int): ServerSocket = ServerSocket(port, 0, LOOPBACK).also { listening ->
        thread(isDaemon = true) {
            runCatching {
                while (true) relay(listening.accept())
            }
        }
    }

    private fun relay(caller: Socket) {
        val callee = Socket(LOOPBACK, targetPort)
        connections.addAll(listOf(caller, callee))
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
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}
