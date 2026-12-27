package com.hoppingmall.common.grpc

import io.grpc.ForwardingServerCall
import io.grpc.ForwardingServerCallListener
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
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
        val openCall = pools.open(call.methodDescriptor.fullMethodName)
        val listener = try {
            DispatcherContext(dispatcher).interceptCall(FinishingCall(call, openCall), headers, next)
        } catch (e: Throwable) {
            openCall.finish()
            throw e
        }
        return object : ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT>(listener) {
            override fun onMessage(message: ReqT) {
                dispatcher.handlerMayRun = true
                super.onMessage(message)
            }
        }
    }

    private class FinishingCall<ReqT, RespT>(
        call: ServerCall<ReqT, RespT>,
        private val openCall: GrpcHandlerPools.OpenCall
    ) : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
        override fun close(status: Status, trailers: Metadata) {
            try {
                super.close(status, trailers)
            } finally {
                openCall.finish()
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
