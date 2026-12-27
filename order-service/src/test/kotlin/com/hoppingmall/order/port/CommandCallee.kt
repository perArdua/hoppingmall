package com.hoppingmall.order.port

import java.time.Duration

interface CommandCallee {

    val received: List<ReceivedCommand>

    fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome)

    fun refusesConnections()

    fun forgetEverything()
}

enum class CommandKind { RESERVE, CONFIRM, CANCEL, CANCEL_CONFIRMED, INCREASE, CANCEL_PAYMENT }

data class ReceivedCommand(
    val kind: CommandKind,
    val items: List<Pair<Long, Int>> = emptyList(),
    val reservationIds: List<String> = emptyList(),
    val orderId: Long? = null,
    val requestKey: String? = null,
    val budget: Duration? = null,
    val internalToken: String? = null
)

sealed interface CalleeOutcome {
    data class Reserved(val reservationIds: Map<Long, String>) : CalleeOutcome
    data class Confirmed(val confirmed: Boolean) : CalleeOutcome
    data object Done : CalleeOutcome
    data class Refused(val refusal: Refusal) : CalleeOutcome
    data object Failed : CalleeOutcome
    data object TemporarilyUnavailable : CalleeOutcome
    data object NoContent : CalleeOutcome
    data object ConnectionLost : CalleeOutcome
    data object NoAnswer : CalleeOutcome
    data class After(val action: () -> Unit, val outcome: CalleeOutcome) : CalleeOutcome

    companion object {
        fun late(delay: Duration, outcome: CalleeOutcome): CalleeOutcome = After({ Thread.sleep(delay) }, outcome)
    }
}

enum class Refusal(val code: String) {
    SOLD_OUT("INV002"),
    BUSY("INV005"),
    BUDGET_EXCEEDED("INV006"),
    INVALID_QUANTITY("INV007"),
    REQUEST_KEY_REUSED("INV009"),
    MALFORMED_REQUEST_KEY("INV010"),
    INVENTORY_NOT_FOUND("INV001"),
    MISSING_INCREASE_KEY("IRK001"),
    MALFORMED_REQUEST("C001"),
    CALLER_NOT_TRUSTED("A001"),
    INVALID_STATE("C002"),
    DUPLICATE_RESOURCE("C003"),
    PAYMENT_NOT_FOUND(""),
    PAYMENT_IN_PROGRESS("PAY013"),
    PAYMENT_NOT_CANCELLABLE("PAY006")
}
