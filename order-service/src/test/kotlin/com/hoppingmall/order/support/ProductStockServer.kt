package com.hoppingmall.order.support

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProductStockServer {

    enum class Answer { APPLY, APPLY_AND_LOSE_ANSWER }

    private data class Reservation(val productId: Long, val quantity: Int, var status: String)

    private val plannedAnswers = ConcurrentLinkedQueue<Answer>()
    private val stocks = mutableMapOf<Long, Int>()
    private val reservations = mutableMapOf<String, Reservation>()
    private val appliedKeys = mutableSetOf<String>()
    private val lostAnswers = CopyOnWriteArrayList<CountDownLatch>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
        it.executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        it.createContext(INVENTORY_PATH) { exchange -> handle(exchange) }
        it.start()
    }

    val received = CopyOnWriteArrayList<String>()

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    @Synchronized
    fun reset() {
        releaseLostAnswers()
        plannedAnswers.clear()
        stocks.clear()
        reservations.clear()
        appliedKeys.clear()
        received.clear()
    }

    fun answerNext(vararg answers: Answer) {
        plannedAnswers.addAll(answers)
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

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readAllBytes()
        val path = exchange.requestURI.path.removePrefix(INVENTORY_PATH)
        val query = exchange.requestURI.query
        val requestKey = exchange.requestHeaders.getFirst(REQUEST_KEY_HEADER)
        received.add(listOfNotNull(path, query, requestKey?.let { "key=$it" }, body.decodeToString().ifEmpty { null }).joinToString(" "))
        when (plannedAnswers.poll() ?: Answer.APPLY) {
            Answer.APPLY -> {
                apply(path, query, requestKey, body)
                exchange.sendResponseHeaders(200, -1)
            }
            Answer.APPLY_AND_LOSE_ANSWER -> {
                apply(path, query, requestKey, body)
                val lost = CountDownLatch(1).also { lostAnswers.add(it) }
                runCatching { lost.await(LOST_ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS) }
            }
        }
        exchange.close()
    }

    @Synchronized
    private fun apply(path: String, query: String?, requestKey: String?, body: ByteArray) {
        if (requestKey != null && !appliedKeys.add(requestKey)) return
        when {
            path == "/reservations/batch-cancel" -> cancel(readIds(body), CANCELLABLE)
            path == "/reservations/batch-cancel-confirmed" -> cancel(readIds(body), setOf("CONFIRMED"))
            path.endsWith("/increase") -> {
                val productId = path.removePrefix("/").substringBefore("/").toLong()
                val quantity = query!!.substringAfter("quantity=").substringBefore("&").toInt()
                stocks[productId] = stocks.getValue(productId) + quantity
            }
            else -> error("정해 두지 않은 재고 요청: $path")
        }
    }

    private fun cancel(reservationIds: List<String>, statuses: Set<String>) {
        reservationIds.distinct().mapNotNull { reservations[it] }.filter { it.status in statuses }.forEach {
            it.status = "CANCELLED"
            stocks[it.productId] = stocks.getValue(it.productId) + it.quantity
        }
    }

    private fun readIds(body: ByteArray): List<String> = objectMapper.readTree(body).map { it.asText() }

    private fun releaseLostAnswers() {
        lostAnswers.forEach { it.countDown() }
        lostAnswers.clear()
    }

    companion object {
        private const val INVENTORY_PATH = "/internal/api/v1/inventory"
        private const val REQUEST_KEY_HEADER = "X-Request-Key"
        private const val LOST_ANSWER_LIMIT_SECONDS = 20L
        private val CANCELLABLE = setOf("RESERVED", "CLAIMED")
        private val objectMapper = ObjectMapper()
    }
}
