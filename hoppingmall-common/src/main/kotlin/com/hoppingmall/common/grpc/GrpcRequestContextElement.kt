package com.hoppingmall.common.grpc

import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Scope
import kotlinx.coroutines.ThreadContextElement
import org.slf4j.MDC
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class GrpcRequestContextElement(
    private val span: Span,
    private val values: Map<String, String>
) : AbstractCoroutineContextElement(Key), ThreadContextElement<GrpcRequestContextElement.Previous> {

    override fun updateThreadContext(context: CoroutineContext): Previous = enter()

    override fun restoreThreadContext(context: CoroutineContext, oldState: Previous) = oldState.restore()

    inline fun <T> onCurrentThread(block: () -> T): T {
        val previous = enter()
        try {
            return block()
        } finally {
            previous.restore()
        }
    }

    private fun enter(): Previous {
        val mdc = MDC.getCopyOfContextMap()
        MDC.setContextMap(values)
        return Previous(mdc, span.makeCurrent())
    }

    class Previous(private val mdc: Map<String, String>?, private val scope: Scope) {
        fun restore() {
            scope.close()
            if (mdc == null) MDC.clear() else MDC.setContextMap(mdc)
        }
    }

    companion object Key : CoroutineContext.Key<GrpcRequestContextElement>
}
