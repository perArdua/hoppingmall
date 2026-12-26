package com.hoppingmall.settlement.port

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpQueryCallee : QueryCallee, AutoCloseable {

    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0), 0)
    private val received = CopyOnWriteArrayList<ReceivedRequest>()

    @Volatile
    private var reply: (HttpExchange) -> Unit = {}

    @Volatile
    private var released = CountDownLatch(1)

    @Volatile
    var reachable = true
        private set

    val url: String = "http://$LOOPBACK:${server.address.port}"

    val requests: List<ReceivedRequest>
        get() = received.toList()

    init {
        server.executor = executor
        server.createContext("/") { exchange ->
            received.add(
                ReceivedRequest(
                    exchange.requestMethod,
                    exchange.requestURI,
                    exchange.requestBody.readBytes().decodeToString(),
                    exchange.requestHeaders.toMap()
                )
            )
            reply(exchange)
        }
        server.start()
    }

    fun answers(body: String) {
        reply = { respond(it, 200, body) }
    }

    fun closesFirstConnectionThenAnswers(body: String) {
        reply = {
            answers(body)
            it.close()
        }
    }

    fun breaksOffWhileAnswering() {
        reply = {
            it.responseHeaders.set("Content-Type", "application/json")
            it.sendResponseHeaders(200, 100)
            it.responseBody.write("{".toByteArray())
            it.responseBody.flush()
            it.close()
        }
    }

    override fun answersAbsent() = respondsWith(404)

    override fun answersRequestInvalid() = respondsWith(400)

    override fun answersCallerNotTrusted() = respondsWith(401)

    fun answersConflict() = respondsWith(409)

    override fun answersInternalError() = respondsWith(500)

    override fun answersTemporarilyUnavailable() = respondsWith(503)

    override fun refusesConnection() {
        reachable = false
    }

    override fun closesConnectionWithoutAnswering() {
        reply = { it.close() }
    }

    override fun neverAnswers() {
        val waiting = released
        reply = {
            waiting.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
            it.close()
        }
    }

    override fun sendsUndecodableBytes() = answers("""{"code":"SUCCESS","data":""")

    override fun timesAsked(): Int = received.size

    override fun internalTokensReceived(): List<String?> = received.map { it.header("X-Internal-Token") }

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        reachable = true
        reply = {}
        received.clear()
    }

    override fun close() {
        released.countDown()
        server.stop(0)
        executor.shutdownNow()
    }

    private fun respondsWith(status: Int) {
        reply = { respond(it, status, """{"code":"STUB","message":"stub"}""") }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.responseHeaders.set("Connection", "close")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) NO_BODY else bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    data class ReceivedRequest(
        val method: String,
        val uri: URI,
        val body: String,
        private val headers: Map<String, List<String>>
    ) {
        fun header(name: String): String? =
            headers.entries.singleOrNull { it.key.equals(name, ignoreCase = true) }?.value?.singleOrNull()
    }

    companion object {
        const val UNREACHABLE_URL = "http://127.0.0.1:1"
        private const val LOOPBACK = "127.0.0.1"
        private const val NO_BODY = -1L
        private const val LONGER_THAN_ANY_CALLER_WAITS_SECONDS = 60L
    }
}
