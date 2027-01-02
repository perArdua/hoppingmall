package com.hoppingmall.order.port

import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.io.IOException

class GrpcPortFailureReader(private val httpReader: PortFailureReader) : PortFailureReader {

    override fun read(thrown: Throwable): PortFailure = when (thrown) {
        is InventorySoldOutException -> PortFailure(FailureKind.REFUSED, "INV002")
        is InventoryBusyException -> PortFailure(FailureKind.REFUSED, thrown.errorCode)
        is ReservationKeyConflictException -> PortFailure(FailureKind.REFUSED, "INV009")
        is InventoryRequestRefusedException -> PortFailure(FailureKind.REFUSED, thrown.errorCode)
        is StatusRuntimeException ->
            if (thrown.status.code in NO_ANSWER || thrown.cause is IOException) PortFailure(FailureKind.UNREACHABLE)
            else PortFailure(FailureKind.FAILED)
        else -> httpReader.read(thrown)
    }

    private companion object {
        val NO_ANSWER = setOf(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED)
    }
}
