package com.hoppingmall.common.grpc

import com.hoppingmall.common.BusinessException
import com.hoppingmall.common.CommonErrorCode
import com.hoppingmall.common.ErrorCode
import com.hoppingmall.common.isUniqueViolation
import com.hoppingmall.common.violatedConstraintName
import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import java.util.concurrent.CancellationException

class GrpcServerExceptionMappingInterceptor : ServerInterceptor {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>
    ): ServerCall.Listener<ReqT> = next.startCall(ExceptionMappingCall(call), headers)

    private inner class ExceptionMappingCall<ReqT, RespT>(
        call: ServerCall<ReqT, RespT>
    ) : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {

        override fun close(status: Status, trailers: Metadata) {
            val failure = failureThrownByHandler(status, trailers, isCancelled)
            if (failure == null) {
                super.close(status, trailers)
                return
            }
            val answer = answerTo(failure, methodDescriptor.fullMethodName)
            super.close(answer.status, Metadata().apply { put(GrpcErrorTrailers.ERROR_CODE, answer.errorCode.code) })
        }
    }

    private fun failureThrownByHandler(status: Status, trailers: Metadata, callCancelled: Boolean): Throwable? {
        val cause = status.cause ?: return null
        if (cause is StatusException || cause is StatusRuntimeException) return null
        if (cause is CancellationException) {
            val sentAsCancelled = status.code == Status.Code.CANCELLED && status.description == null
            return cause.takeIf { sentAsCancelled && !callCancelled }
        }
        val derived = Status.fromThrowable(cause)
        val derivedTrailers = Status.trailersFromThrowable(cause)
        val sameStatus = status.code == derived.code && status.description == derived.description
        val sameTrailers = derivedTrailers == null || derivedTrailers === trailers
        return cause.takeIf { sameStatus && sameTrailers }
    }

    private fun answerTo(failure: Throwable, method: String): Answer = when {
        failure is BusinessException -> logged(refusalCode(failure.errorCode.status), failure.errorCode, failure, method) {
            log.warn(
                "BusinessException: method={}, code={}, message={}", method, failure.errorCode.code, failure.errorCode.message
            )
        }
        failure is IllegalArgumentException -> logged(Status.Code.INVALID_ARGUMENT, CommonErrorCode.INVALID_INPUT, failure, method) {
            log.warn("IllegalArgument: method={}, message={}", method, failure.message)
        }
        failure is IllegalStateException -> logged(Status.Code.INTERNAL, CommonErrorCode.INVALID_STATE, failure, method) {
            log.warn("IllegalState: method={}, message={}", method, failure.message, failure)
        }
        failure is DataIntegrityViolationException && failure.isUniqueViolation() ->
            logged(Status.Code.INTERNAL, CommonErrorCode.DUPLICATE_RESOURCE, failure, method) {
                log.warn("DuplicateResource: method={}, constraint={}", method, failure.violatedConstraintName())
            }
        else -> Answer(Status.INTERNAL.withCause(failure), CommonErrorCode.INTERNAL_ERROR)
    }

    private fun logged(
        code: Status.Code,
        errorCode: ErrorCode,
        failure: Throwable,
        method: String,
        write: () -> Unit
    ): Answer {
        runCatching(write).recoverCatching {
            log.warn("{}: method={}, code={}", failure.javaClass.name, method, errorCode.code)
        }
        return Answer(
            code.toStatus().withDescription(errorCode.message).withCause(GrpcLoggedFailure(errorCode.code)), errorCode
        )
    }

    private fun refusalCode(status: HttpStatus): Status.Code = when {
        status == HttpStatus.BAD_REQUEST -> Status.Code.INVALID_ARGUMENT
        status == HttpStatus.UNAUTHORIZED -> Status.Code.UNAUTHENTICATED
        status == HttpStatus.FORBIDDEN -> Status.Code.PERMISSION_DENIED
        status == HttpStatus.NOT_FOUND -> Status.Code.NOT_FOUND
        status == HttpStatus.TOO_MANY_REQUESTS -> Status.Code.ABORTED
        status.is4xxClientError -> Status.Code.FAILED_PRECONDITION
        else -> Status.Code.INTERNAL
    }

    private class Answer(val status: Status, val errorCode: ErrorCode)
}
