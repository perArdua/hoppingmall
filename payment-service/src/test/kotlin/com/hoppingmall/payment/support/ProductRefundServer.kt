package com.hoppingmall.payment.support

import com.hoppingmall.payment.port.CommandKind
import com.hoppingmall.payment.port.ProductCommandServer
import com.hoppingmall.payment.port.ReceivedCommand
import io.grpc.Status
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProductRefundServer {

    enum class Answer { APPLY, REFUSE, APPLY_AND_LOSE_ANSWER }

    private val plannedAnswers = ConcurrentLinkedQueue<Answer>()
    private val increased = ConcurrentHashMap<Long, Int>()
    private val refunded = ConcurrentHashMap<Long, Int>()
    private val appliedKeys = ConcurrentHashMap.newKeySet<String>()
    private val lostAnswers = CopyOnWriteArrayList<CountDownLatch>()

    val received = CopyOnWriteArrayList<String>()

    private val server = ProductCommandServer(::handle)

    val address: String get() = "static://127.0.0.1:${server.port}"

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

    private fun handle(command: ReceivedCommand) {
        val requestKey = checkNotNull(command.requestKey)
        val totals = if (command.kind == CommandKind.INCREASE_STOCK) increased else refunded
        received.add("${command.kind} product=${command.targetId} quantity=${command.quantity} key=$requestKey")
        val answer = plannedAnswers.poll() ?: Answer.APPLY
        if (answer == Answer.REFUSE) throw Status.INTERNAL.asRuntimeException()
        if (appliedKeys.add(requestKey)) {
            totals.merge(command.targetId, checkNotNull(command.quantity).toInt(), Int::plus)
        }
        if (answer == Answer.APPLY_AND_LOSE_ANSWER) {
            val lost = CountDownLatch(1).also { lostAnswers.add(it) }
            lost.await(LOST_ANSWER_LIMIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    companion object {
        private const val LOST_ANSWER_LIMIT_SECONDS = 20L
    }
}
