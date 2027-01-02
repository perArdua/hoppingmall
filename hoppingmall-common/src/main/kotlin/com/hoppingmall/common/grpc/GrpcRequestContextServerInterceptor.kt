package com.hoppingmall.common.grpc

import com.hoppingmall.common.config.MdcFilter
import io.grpc.ForwardingServerCallListener
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.kotlin.CoroutineContextServerInterceptor
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanId
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceId
import io.opentelemetry.api.trace.TraceState
import java.util.UUID
import kotlin.coroutines.CoroutineContext

class GrpcRequestContextServerInterceptor(
    private val serviceName: String
) : ServerInterceptor {

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>
    ): ServerCall.Listener<ReqT> {
        val span = Span.current().takeIf { it.spanContext.isValid } ?: callerSpan(headers)
        val context = GrpcRequestContextElement(span, requestValues(span.spanContext, headers))
        val listener = context.onCurrentThread { CoroutineHandlerContext(context).interceptCall(call, headers, next) }
        return RequestContextListener(listener, context)
    }

    private fun callerSpan(headers: Metadata): Span {
        val traceId = headers.get(GrpcRequestContextKeys.TRACE_ID)?.takeIf { TraceId.isValid(it) } ?: randomHex()
        val spanId = randomHex().take(SpanId.getLength())
        return Span.wrap(
            SpanContext.createFromRemoteParent(traceId, spanId, TraceFlags.getDefault(), TraceState.getDefault())
        )
    }

    private fun randomHex(): String = UUID.randomUUID().toString().replace("-", "")

    private fun requestValues(span: SpanContext, headers: Metadata): Map<String, String> = buildMap {
        put(MdcFilter.TRACE_ID_KEY, span.traceId)
        put(SPAN_ID_KEY, span.spanId)
        put(MdcFilter.SERVICE_KEY, serviceName)
        headers.get(GrpcRequestContextKeys.USER_ID)
            ?.takeIf { it.matches(USER_ID_PATTERN) }
            ?.let { put(MdcFilter.USER_ID_KEY, it) }
        headers.get(GrpcRequestContextKeys.GLOBAL_TRACE_ID)
            ?.takeIf { MdcFilter.isValidTraceId(it) }
            ?.let { put(MdcFilter.GLOBAL_TRACE_ID_KEY, it) }
    }

    private class CoroutineHandlerContext(private val context: CoroutineContext) : CoroutineContextServerInterceptor() {
        override fun coroutineContext(call: ServerCall<*, *>, headers: Metadata): CoroutineContext = context
    }

    private class RequestContextListener<ReqT>(
        delegate: ServerCall.Listener<ReqT>,
        private val context: GrpcRequestContextElement
    ) : ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT>(delegate) {

        override fun onMessage(message: ReqT) = context.onCurrentThread { super.onMessage(message) }

        override fun onHalfClose() = context.onCurrentThread { super.onHalfClose() }

        override fun onCancel() = context.onCurrentThread { super.onCancel() }

        override fun onComplete() = context.onCurrentThread { super.onComplete() }

        override fun onReady() = context.onCurrentThread { super.onReady() }
    }

    private companion object {
        const val SPAN_ID_KEY = "spanId"
        val USER_ID_PATTERN = Regex("[0-9]{1,19}")
    }
}
