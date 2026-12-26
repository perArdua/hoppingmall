package com.hoppingmall.payment.support

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProductRefundServer {

    enum class Answer { APPLY, REFUSE, APPLY_AND_LOSE_ANSWER }

    private val plannedAnswers = ConcurrentLinkedQueue<Answer>()
    private val increased = ConcurrentHashMap<Long, Int>()
    private val refunded = ConcurrentHashMap<Long, Int>()
    private val appliedKeys = ConcurrentHashMap.newKeySet<String>()
    private val lostAnswers = CopyOnWriteArrayList<CountDownLatch>()

    val received = CopyOnWriteArrayList<String>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
        it.executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        it.createContext("/internal/api/v1/inventory/") { exchange -> handle(exchange, increased) }
        it.createContext("/internal/api/v1/product-statistics/") { exchange -> handle(exchange, refunded) }
        it.start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    fun reset() {
        lostAnswers.forEach { it.countDown() }
        lostAnswers.clear()
        plannedAnswers.clear()
        increased.clear()
        refunded.clear()
        appliedKeys.clear()
        received.clear()
    }

    fun answerNext(vararg answers: Answer) {
        plannedAnswers.addAll(answers)
    }

    fun increasedStock(productId: Long): Int = increased[productId] ?: 0

    fun refundedStatistics(productId: Long): Int = refunded[productId] ?: 0

    private fun handle(exchange: HttpExchange, totals: ConcurrentHashMap<Long, Int>) {
        exchange.requestBody.readAllBytes()
        val path = exchange.requestURI.path.removePrefix("/internal/api/v1")
        val query = exchange.requestURI.query
        val requestKey = exchange.requestHeaders.getFirst("X-Request-Key")
        received.add(listOfNotNull(path, query, requestKey?.let { "key=$it" }).joinToString(" "))
        val answer = plannedAnswers.poll() ?: Answer.APPLY
        if (answer != Answer.REFUSE && (requestKey == null || appliedKeys.add(requestKey))) {
            totals.merge(path.split("/")[2].toLong(), query.substringAfter("quantity=").substringBefore("&").toInt(), Int::plus)
        }
        if (answer == Answer.APPLY_AND_LOSE_ANSWER) {
            val lost = CountDownLatch(1).also { lostAnswers.add(it) }
            lost.await(LOST_ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS)
        } else {
            exchange.sendResponseHeaders(if (answer == Answer.REFUSE) 503 else 200, -1)
        }
        exchange.close()
    }

    companion object {
        private const val LOST_ANSWER_LIMIT_SECONDS = 20L
    }
}
