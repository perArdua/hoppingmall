package com.hoppingmall.payment.port

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpCommandCallee : CommandCallee, AutoCloseable {

    private val objectMapper = ObjectMapper()
    private val executor = Executors.newCachedThreadPool()
    private val planned = ConcurrentHashMap<CommandKind, ArrayDeque<CalleeOutcome>>()
    private val requests = CopyOnWriteArrayList<ReceivedCommand>()
    private val address: InetSocketAddress = ServerSocket(0, 0, LOOPBACK).use { InetSocketAddress(LOOPBACK, it.localPort) }

    @Volatile
    private var released = CountDownLatch(1)
    private var server: HttpServer? = start()

    val url: String = "http://127.0.0.1:${address.port}"

    override val received: List<ReceivedCommand>
        get() = requests.toList()

    override fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome) {
        planned[kind] = ArrayDeque(outcomes.toList())
    }

    override fun refusesConnections() {
        server?.stop(0)
        server = null
    }

    override fun forgetEverything() {
        released.countDown()
        released = CountDownLatch(1)
        planned.clear()
        requests.clear()
        if (server == null) server = start()
    }

    override fun close() {
        released.countDown()
        server?.stop(0)
        executor.shutdownNow()
    }

    private fun start(): HttpServer = HttpServer.create(address, 0).also {
        it.executor = executor
        it.createContext("/", ::handle)
        it.start()
    }

    private fun handle(exchange: HttpExchange) {
        val command = commandIn(exchange)
        requests.add(command)
        answer(exchange, nextOutcome(command.kind))
    }

    private fun nextOutcome(kind: CommandKind): CalleeOutcome {
        val outcomes = planned[kind] ?: return CalleeOutcome.Done
        return synchronized(outcomes) { if (outcomes.size > 1) outcomes.removeFirst() else outcomes.first() }
    }

    private fun answer(exchange: HttpExchange, outcome: CalleeOutcome) {
        when (outcome) {
            CalleeOutcome.Done -> respond(exchange, 200, "")
            is CalleeOutcome.Refused -> respond(exchange, statusOf(outcome.refusal), outcome.refusal.code?.let(::errorBody).orEmpty())
            CalleeOutcome.Failed -> respond(exchange, 500, errorBody("S001"))
            CalleeOutcome.TemporarilyUnavailable -> respond(exchange, 503, errorBody("UNAVAILABLE"))
            CalleeOutcome.ConnectionLost -> exchange.close()
            CalleeOutcome.NoAnswer -> {
                released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
                exchange.close()
            }
        }
    }

    private fun statusOf(refusal: Refusal): Int = when (refusal) {
        Refusal.CALLER_NOT_TRUSTED -> 401
        Refusal.INVENTORY_NOT_FOUND, Refusal.ORDER_NOT_FOUND -> 404
        Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE, Refusal.REFUND_NOT_COMPLETED -> 409
        Refusal.BUSY -> 429
        Refusal.INVALID_STOCK_CHANGE_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.MALFORMED_REQUEST, Refusal.ORDER_NOT_CLOSABLE -> 400
    }

    private fun errorBody(code: String): String = """{"code":"$code","message":"거절","data":null}"""

    private fun commandIn(exchange: HttpExchange): ReceivedCommand {
        check(exchange.requestMethod == "POST")
        val path = exchange.requestURI.path
        val body = exchange.requestBody.readBytes()
        val query = exchange.requestURI.query.orEmpty().split("&").filter { it.contains("=") }.associate { it.substringBefore("=") to it.substringAfter("=") }
        val requestKey = exchange.requestHeaders.getFirst("X-Request-Key")
        val token = exchange.requestHeaders.getFirst("X-Internal-Token")
        INCREASE.matchEntire(path)?.let {
            return ReceivedCommand(
                CommandKind.INCREASE_STOCK, it.groupValues[1].toLong(),
                quantity = query.getValue("quantity").toLong(), requestKey = requestKey, internalToken = token
            )
        }
        REFUND_STATS.matchEntire(path)?.let {
            return ReceivedCommand(
                CommandKind.ADD_REFUND_STATS, it.groupValues[1].toLong(),
                quantity = query.getValue("quantity").toLong(), amount = query.getValue("amount").toBigDecimal(),
                productPrice = objectMapper.readTree(body).path("product_price").takeIf { price -> price.isNumber }?.asText()?.toBigDecimal(),
                requestKey = requestKey, internalToken = token
            )
        }
        val orderId = checkNotNull(CLOSE_ORDER.matchEntire(path)) { path }.groupValues[1].toLong()
        return ReceivedCommand(CommandKind.CLOSE_ORDER, orderId, internalToken = token)
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.responseHeaders.set("Connection", "close")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val LONGER_THAN_ANY_CALLER_WAITS_SECONDS = 60L
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val INCREASE = Regex("/internal/api/v1/inventory/(\\d+)/increase")
        val REFUND_STATS = Regex("/internal/api/v1/product-statistics/(\\d+)/refund")
        val CLOSE_ORDER = Regex("/internal/api/v1/orders/(\\d+)/cancel")
    }
}
