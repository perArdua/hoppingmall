package com.hoppingmall.order.port

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpCommandCallee : CommandCallee, AutoCloseable {

    private val objectMapper: ObjectMapper = jacksonObjectMapper()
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
        answer(exchange, command, nextOutcome(command.kind) ?: usualAnswer(command))
    }

    private fun nextOutcome(kind: CommandKind): CalleeOutcome? {
        val outcomes = planned[kind] ?: return null
        return synchronized(outcomes) { if (outcomes.size > 1) outcomes.removeFirst() else outcomes.first() }
    }

    private fun usualAnswer(command: ReceivedCommand): CalleeOutcome = when (command.kind) {
        CommandKind.RESERVE -> CalleeOutcome.Reserved(command.items.associate { (productId, _) -> productId to "rsv-$productId-${command.requestKey?.take(8)}" })
        CommandKind.CONFIRM -> CalleeOutcome.Confirmed(true)
        else -> CalleeOutcome.Done
    }

    private fun answer(exchange: HttpExchange, command: ReceivedCommand, outcome: CalleeOutcome) {
        when (outcome) {
            is CalleeOutcome.Reserved -> respond(exchange, 200, objectMapper.writeValueAsString(outcome.reservationIds))
            is CalleeOutcome.Confirmed -> respond(exchange, 200, """{"confirmed":${outcome.confirmed}}""")
            is CalleeOutcome.Refused -> refuse(exchange, outcome.refusal)
            CalleeOutcome.Done, CalleeOutcome.NoContent -> respond(exchange, 200, "")
            CalleeOutcome.Failed -> respond(exchange, 500, errorBody("S001"))
            CalleeOutcome.TemporarilyUnavailable -> respond(exchange, 503, errorBody("UNAVAILABLE"))
            CalleeOutcome.ConnectionLost -> exchange.close()
            CalleeOutcome.NoAnswer -> {
                released.await(LONGER_THAN_ANY_CALLER_WAITS_SECONDS, TimeUnit.SECONDS)
                exchange.close()
            }
            is CalleeOutcome.After -> {
                outcome.action()
                answer(exchange, command, outcome.outcome)
            }
        }
    }

    private fun refuse(exchange: HttpExchange, refusal: Refusal) =
        respond(exchange, statusOf(refusal), if (refusal.code.isEmpty()) "" else errorBody(refusal.code))

    private fun statusOf(refusal: Refusal): Int = when (refusal) {
        Refusal.BUSY, Refusal.BUDGET_EXCEEDED -> 429
        Refusal.REQUEST_KEY_REUSED, Refusal.INVALID_STATE, Refusal.DUPLICATE_RESOURCE, Refusal.PAYMENT_IN_PROGRESS -> 409
        Refusal.INVENTORY_NOT_FOUND, Refusal.PAYMENT_NOT_FOUND -> 404
        Refusal.CALLER_NOT_TRUSTED -> 401
        Refusal.SOLD_OUT, Refusal.INVALID_QUANTITY, Refusal.MALFORMED_REQUEST_KEY, Refusal.MISSING_INCREASE_KEY,
        Refusal.MALFORMED_REQUEST, Refusal.PAYMENT_NOT_CANCELLABLE -> 400
    }

    private fun errorBody(code: String): String = """{"code":"$code","message":"거절","data":null}"""

    private fun commandIn(exchange: HttpExchange): ReceivedCommand {
        check(exchange.requestMethod == "POST")
        val path = exchange.requestURI.path
        val body = exchange.requestBody.readBytes()
        val token = exchange.requestHeaders.getFirst("X-Internal-Token")
        PAYMENT_CANCEL.matchEntire(path)?.let {
            return ReceivedCommand(CommandKind.CANCEL_PAYMENT, orderId = it.groupValues[1].toLong(), internalToken = token)
        }
        INCREASE.matchEntire(path)?.let {
            val quantity = exchange.requestURI.query.removePrefix("quantity=").toInt()
            return ReceivedCommand(
                CommandKind.INCREASE,
                items = listOf(it.groupValues[1].toLong() to quantity),
                requestKey = exchange.requestHeaders.getFirst("X-Request-Key"),
                internalToken = token
            )
        }
        if (path == "$INVENTORY/batch-reserve") {
            val items: List<Map<String, Number>> = objectMapper.readValue(body)
            return ReceivedCommand(
                CommandKind.RESERVE,
                items = items.map { it.getValue("product_id").toLong() to it.getValue("quantity").toInt() },
                requestKey = exchange.requestHeaders.getFirst("X-Reservation-Request-Key"),
                budget = exchange.requestHeaders.getFirst("X-Reserve-Budget-Ms")?.let { Duration.ofMillis(it.toLong()) },
                internalToken = token
            )
        }
        return ReceivedCommand(RESERVATION_COMMANDS.getValue(path), reservationIds = objectMapper.readValue(body), internalToken = token)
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
        const val INVENTORY = "/internal/api/v1/inventory"
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val INCREASE = Regex("$INVENTORY/(\\d+)/increase")
        val PAYMENT_CANCEL = Regex("/internal/api/v1/payments/by-order/(\\d+)/cancel")
        val RESERVATION_COMMANDS = mapOf(
            "$INVENTORY/reservations/batch-confirm" to CommandKind.CONFIRM,
            "$INVENTORY/reservations/batch-cancel" to CommandKind.CANCEL,
            "$INVENTORY/reservations/batch-cancel-confirmed" to CommandKind.CANCEL_CONFIRMED
        )
    }
}
