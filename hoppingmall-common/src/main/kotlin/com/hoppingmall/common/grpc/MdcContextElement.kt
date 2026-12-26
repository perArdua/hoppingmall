package com.hoppingmall.common.grpc

import kotlinx.coroutines.ThreadContextElement
import org.slf4j.MDC
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class MdcContextElement(
    private val values: Map<String, String>
) : AbstractCoroutineContextElement(Key), ThreadContextElement<Map<String, String>?> {

    override fun updateThreadContext(context: CoroutineContext): Map<String, String>? = replaceMdc(values)

    override fun restoreThreadContext(context: CoroutineContext, oldState: Map<String, String>?) {
        replaceMdc(oldState)
    }

    inline fun <T> onCurrentThread(block: () -> T): T {
        val previous = replaceMdc(values)
        try {
            return block()
        } finally {
            replaceMdc(previous)
        }
    }

    private fun replaceMdc(next: Map<String, String>?): Map<String, String>? {
        val previous = MDC.getCopyOfContextMap()
        if (next == null) MDC.clear() else MDC.setContextMap(next)
        return previous
    }

    companion object Key : CoroutineContext.Key<MdcContextElement>
}
