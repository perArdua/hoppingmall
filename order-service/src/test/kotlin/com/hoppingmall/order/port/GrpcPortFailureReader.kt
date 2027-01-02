package com.hoppingmall.order.port

import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.io.IOException

class GrpcPortFailureReader : PortFailureReader {

    override fun read(thrown: Throwable): PortFailure = when (thrown) {
        is InventorySoldOutException -> PortFailure(FailureKind.REFUSED, "INV002")
        is InventoryBusyException -> PortFailure(FailureKind.REFUSED, thrown.errorCode)
        is ReservationKeyConflictException -> PortFailure(FailureKind.REFUSED, "INV009")
        is InventoryRequestRefusedException -> PortFailure(FailureKind.REFUSED, thrown.errorCode)
        is StatusRuntimeException ->
            if (thrown.status.code in NO_ANSWER || thrown.cause is IOException) PortFailure(FailureKind.UNREACHABLE)
            else PortFailure(FailureKind.FAILED)
        is CallNotPermittedException -> PortFailure(FailureKind.NOT_PERMITTED)
        else -> PortFailure(FailureKind.NO_CONTENT).also { check(thrown.message.orEmpty().contains("응답 없음")) { thrown } }
    }

    private companion object {
        val NO_ANSWER = setOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)
    }
}
