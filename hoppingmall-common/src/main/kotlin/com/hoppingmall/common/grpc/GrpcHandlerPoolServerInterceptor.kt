package com.hoppingmall.common.grpc

import io.grpc.ForwardingServerCallListener
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.kotlin.CoroutineContextServerInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext

class GrpcHandlerPoolServerInterceptor(
    private val pools: GrpcHandlerPools
) : ServerInterceptor {

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>
    ): ServerCall.Listener<ReqT> {
        val dispatcher = HandlerDispatcher(
            pools.dispatcherOf(call.methodDescriptor.fullMethodName),
            handlerMayRun = !call.methodDescriptor.type.clientSendsOneMessage()
        )
        val listener = DispatcherContext(dispatcher).interceptCall(call, headers, next)
        return object : ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT>(listener) {
            override fun onMessage(message: ReqT) {
                dispatcher.handlerMayRun = true
                super.onMessage(message)
            }
        }
    }

    private class HandlerDispatcher(
        private val pool: CoroutineDispatcher,
        @Volatile var handlerMayRun: Boolean
    ) : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = handlerMayRun

        override fun dispatch(context: CoroutineContext, block: Runnable) = pool.dispatch(context, block)
    }

    private class DispatcherContext(private val dispatcher: CoroutineDispatcher) : CoroutineContextServerInterceptor() {
        override fun coroutineContext(call: ServerCall<*, *>, headers: Metadata): CoroutineContext = dispatcher
    }
}
