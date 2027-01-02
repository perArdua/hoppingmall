package com.hoppingmall.payment.port

import java.math.BigDecimal

interface CommandCallee {

    val received: List<ReceivedCommand>

    fun willAnswer(kind: CommandKind, vararg outcomes: CalleeOutcome)

    fun refusesConnections()

    fun forgetEverything()
}

enum class CommandKind { INCREASE_STOCK, ADD_REFUND_STATS, CLOSE_ORDER }

data class ReceivedCommand(
    val kind: CommandKind,
    val targetId: Long,
    val quantity: Long? = null,
    val amount: BigDecimal? = null,
    val productPrice: BigDecimal? = null,
    val requestKey: String? = null,
    val internalToken: String? = null
)

sealed interface CalleeOutcome {
    data object Done : CalleeOutcome
    data class Refused(val refusal: Refusal) : CalleeOutcome
    data object Failed : CalleeOutcome
    data object TemporarilyUnavailable : CalleeOutcome
    data object ConnectionLost : CalleeOutcome
    data object NoAnswer : CalleeOutcome
}

enum class Refusal(val code: String?) {
    INVENTORY_NOT_FOUND("INV001"),
    INVALID_STOCK_CHANGE_QUANTITY("INV008"),
    MALFORMED_REQUEST_KEY("IRK001"),
    MALFORMED_REQUEST("C001"),
    BUSY("INV005"),
    INVALID_STATE("C002"),
    DUPLICATE_RESOURCE("C003"),
    CALLER_NOT_TRUSTED("A001"),
    ORDER_NOT_FOUND(null),
    REFUND_NOT_COMPLETED("RFD014"),
    ORDER_NOT_CLOSABLE("ORD003")
}
