package com.hoppingmall.common.grpc

import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import org.slf4j.LoggerFactory

class GrpcServerErrorLogInterceptor : ServerInterceptor {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>
    ): ServerCall.Listener<ReqT> = next.startCall(ErrorLoggingCall(call), headers)

    private inner class ErrorLoggingCall<ReqT, RespT>(
        call: ServerCall<ReqT, RespT>
    ) : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {

        override fun close(status: Status, trailers: Metadata) {
            if (status.code !in NOT_SERVER_FAULT_CODES && status.cause !is GrpcLoggedFailure) {
                runCatching { logFault(status) }.recoverCatching { logFaultWithoutDetail(status) }
            }
            super.close(status, trailers)
        }

        private fun logFault(status: Status) {
            log.error(
                "UnhandledException: method={}, status={}, message={}",
                methodDescriptor.fullMethodName,
                status.code,
                status.description ?: status.cause?.message,
                status.cause
            )
        }

        private fun logFaultWithoutDetail(status: Status) {
            log.error(
                "UnhandledException: method={}, status={}, exception={}",
                methodDescriptor.fullMethodName,
                status.code,
                status.cause?.javaClass?.name
            )
        }
    }

    private companion object {
        val NOT_SERVER_FAULT_CODES: Set<Status.Code> =
            GrpcRequestAnswerPredicate.REQUEST_ANSWER_CODES + setOf(Status.Code.OK, Status.Code.CANCELLED)
    }
}
