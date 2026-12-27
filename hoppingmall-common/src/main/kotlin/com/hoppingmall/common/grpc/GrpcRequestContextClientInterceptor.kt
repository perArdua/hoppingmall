package com.hoppingmall.common.grpc

import com.hoppingmall.common.config.MdcFilter
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import org.slf4j.MDC

class GrpcRequestContextClientInterceptor : ClientInterceptor {

    override fun <ReqT, RespT> interceptCall(
        method: MethodDescriptor<ReqT, RespT>,
        callOptions: CallOptions,
        next: Channel
    ): ClientCall<ReqT, RespT> =
        object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
            override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                MDC.get(MdcFilter.TRACE_ID_KEY)?.let { headers.put(GrpcRequestContextKeys.TRACE_ID, it) }
                MDC.get(MdcFilter.GLOBAL_TRACE_ID_KEY)?.takeIf { MdcFilter.isValidTraceId(it) }
                    ?.let { headers.put(GrpcRequestContextKeys.GLOBAL_TRACE_ID, it) }
                MDC.get(MdcFilter.USER_ID_KEY)?.let { headers.put(GrpcRequestContextKeys.USER_ID, it) }
                super.start(responseListener, headers)
            }
        }
}
