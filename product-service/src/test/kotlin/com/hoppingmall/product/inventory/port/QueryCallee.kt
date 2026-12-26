package com.hoppingmall.product.inventory.port

interface QueryCallee {
    fun answersAbsent()
    fun answersRequestInvalid()
    fun answersCallerNotTrusted()
    fun answersInternalError()
    fun answersTemporarilyUnavailable()
    fun refusesConnection()
    fun closesConnectionWithoutAnswering()
    fun neverAnswers()
    fun sendsUndecodableBytes()
    fun timesAsked(): Int
    fun internalTokensReceived(): List<String?>
    fun forgetEverything()
}
