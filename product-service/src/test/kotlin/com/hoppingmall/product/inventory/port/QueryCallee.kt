package com.hoppingmall.product.inventory.port

interface QueryCallee {
    fun saysAbsent()
    fun rejectsRequest()
    fun rejectsCaller()
    fun reportsConflict()
    fun fails()
    fun isTemporarilyUnavailable()
    fun isUnreachable()
    fun hangsUp()
    fun isTooSlow()
    fun answersGarbage()
    fun timesAsked(): Int
    fun forgetEverything()
}
