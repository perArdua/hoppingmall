package com.hoppingmall.order.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProductStockServer {

    enum class Answer { APPLY, REFUSE, NOT_CONFIRMED, APPLY_AND_LOSE_ANSWER, APPLY_AND_FAIL }

    class HeldRequest internal constructor(internal val beforeApply: Boolean) {
        private val arrived = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun awaitArrival() {
            check(arrived.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) { "붙잡을 재고 요청이 오지 않았다" }
        }

        fun release() = released.countDown()

        internal fun hold() {
            arrived.countDown()
            runCatching { released.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS) }
        }
    }

    private data class Reservation(val productId: Long, val quantity: Int, var status: String)

    private val address: InetSocketAddress = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        .use { InetSocketAddress(InetAddress.getLoopbackAddress(), it.localPort) }

    private val plannedAnswers = ConcurrentLinkedQueue<Answer>()
    private val plannedHolds = ConcurrentLinkedQueue<HeldRequest>()
    private val heldRequests = CopyOnWriteArrayList<HeldRequest>()
    private val stocks = mutableMapOf<Long, Int>()
    private val reservations = mutableMapOf<String, Reservation>()
    private val appliedKeys = mutableSetOf<String>()
    private val lostAnswers = CopyOnWriteArrayList<CountDownLatch>()

    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    @Volatile
    var defaultAnswer: Answer = Answer.APPLY

    val received = CopyOnWriteArrayList<String>()

    val url: String get() = "http://127.0.0.1:${address.port}"

    fun start() {
        if (server != null) return
        val threads = Executors.newCachedThreadPool()
        server = HttpServer.create(address, 0).also {
            it.executor = threads
            it.createContext(INVENTORY_PATH) { exchange -> handle(exchange) }
            it.start()
        }
        executor = threads
    }

    fun stop() {
        releaseLostAnswers()
        server?.stop(0)
        executor?.shutdownNow()
        server = null
        executor = null
    }

    @Synchronized
    fun reset() {
        releaseLostAnswers()
        plannedAnswers.clear()
        plannedHolds.clear()
        defaultAnswer = Answer.APPLY
        stocks.clear()
        reservations.clear()
        appliedKeys.clear()
        received.clear()
    }

    fun answerNext(vararg answers: Answer) {
        plannedAnswers.addAll(answers)
    }

    fun holdNextRequest(): HeldRequest = planHold(beforeApply = true)

    fun holdNextAnswer(): HeldRequest = planHold(beforeApply = false)

    private fun planHold(beforeApply: Boolean): HeldRequest =
        HeldRequest(beforeApply).also {
            heldRequests.add(it)
            plannedHolds.add(it)
        }

    @Synchronized
    fun putStock(productId: Long, quantity: Int) {
        stocks[productId] = quantity
    }

    @Synchronized
    fun putReservation(reservationId: String, productId: Long, quantity: Int, status: String) {
        reservations[reservationId] = Reservation(productId, quantity, status)
    }

    @Synchronized
    fun stock(productId: Long): Int = stocks.getValue(productId)

    @Synchronized
    fun reservationStatus(reservationId: String): String = reservations.getValue(reservationId).status

    fun increaseAsPaymentService(productId: Long, quantity: Int, requestKey: String) {
        val request = HttpRequest.newBuilder(URI.create("$url$INVENTORY_PATH/$productId/increase?quantity=$quantity"))
            .header(REQUEST_KEY_HEADER, requestKey)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        val status = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        check(status == 200) { "환불 재고 증가 응답 $status" }
    }

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readAllBytes()
        val path = exchange.requestURI.path.removePrefix(INVENTORY_PATH)
        val query = exchange.requestURI.query
        val requestKey = exchange.requestHeaders.getFirst(REQUEST_KEY_HEADER)
        received.add(listOfNotNull(path, query, requestKey?.let { "key=$it" }, body.decodeToString().ifEmpty { null }).joinToString(" "))
        val held = plannedHolds.poll()
        if (held?.beforeApply == true) held.hold()
        when (plannedAnswers.poll() ?: defaultAnswer) {
            Answer.APPLY -> {
                val applied = apply(path, query, requestKey, body)
                if (held?.beforeApply == false) held.hold()
                answer(exchange, 200, applied)
            }
            Answer.NOT_CONFIRMED -> {
                if (held?.beforeApply == false) held.hold()
                answer(exchange, 200, """{"confirmed":false}""")
            }
            Answer.REFUSE -> answer(exchange, 503, "")
            Answer.APPLY_AND_FAIL -> {
                apply(path, query, requestKey, body)
                answer(exchange, 504, "")
            }
            Answer.APPLY_AND_LOSE_ANSWER -> {
                apply(path, query, requestKey, body)
                val lost = CountDownLatch(1).also { lostAnswers.add(it) }
                runCatching { lost.await(LOST_ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS) }
                exchange.close()
            }
        }
    }

    @Synchronized
    private fun apply(path: String, query: String?, requestKey: String?, body: ByteArray): String {
        if (requestKey != null && !appliedKeys.add(requestKey)) return ""
        when {
            path == "/reservations/batch-confirm" -> return confirm(readIds(body))
            path == "/reservations/batch-cancel" -> cancel(readIds(body), CANCELLABLE)
            path == "/reservations/batch-cancel-confirmed" -> cancel(readIds(body), setOf("CONFIRMED"))
            path.endsWith("/cancel") -> cancel(listOf(path.removePrefix("/reservations/").removeSuffix("/cancel")), CANCELLABLE)
            path.endsWith("/increase") -> {
                val productId = path.removePrefix("/").substringBefore("/").toLong()
                val quantity = query!!.substringAfter("quantity=").substringBefore("&").toInt()
                stocks[productId] = stocks.getValue(productId) + quantity
            }
            else -> error("정해 두지 않은 재고 요청: $path")
        }
        return ""
    }

    private fun confirm(reservationIds: List<String>): String {
        val held = reservationIds.map { reservations[it] }
        val confirmed = held.all { it != null && (it.status in CANCELLABLE || it.status == "CONFIRMED") }
        if (confirmed) held.forEach { it!!.status = "CONFIRMED" }
        return """{"confirmed":$confirmed}"""
    }

    private fun cancel(reservationIds: List<String>, statuses: Set<String>) {
        reservationIds.distinct().mapNotNull { reservations[it] }.filter { it.status in statuses }.forEach {
            it.status = "CANCELLED"
            stocks[it.productId] = stocks.getValue(it.productId) + it.quantity
        }
    }

    private fun readIds(body: ByteArray): List<String> = objectMapper.readTree(body).map { it.asText() }

    private fun answer(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        if (bytes.isNotEmpty()) exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    private fun releaseLostAnswers() {
        lostAnswers.forEach { it.countDown() }
        lostAnswers.clear()
        heldRequests.forEach { it.release() }
        heldRequests.clear()
    }

    companion object {
        private const val INVENTORY_PATH = "/internal/api/v1/inventory"
        private const val REQUEST_KEY_HEADER = "X-Request-Key"
        private const val LOST_ANSWER_LIMIT_SECONDS = 20L
        private const val HOLD_LIMIT_SECONDS = 20L
        private val CANCELLABLE = setOf("RESERVED", "CLAIMED")
        private val objectMapper = ObjectMapper()
    }
}
