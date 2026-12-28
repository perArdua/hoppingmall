package com.hoppingmall.product.grpc

import com.hoppingmall.common.grpc.ConnectBackoffResetClientInterceptor
import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.TerminalCheckRequest
import com.hoppingmall.product.inventory.port.OrderTerminalCheckPort
import net.devh.boot.grpc.client.inject.GrpcClient
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class GrpcOrderTerminalCheckAdapter(
    @GrpcClient("order-service", interceptors = [ConnectBackoffResetClientInterceptor::class]) private val stub: OrderQueryServiceGrpc.OrderQueryServiceBlockingStub
) : OrderTerminalCheckPort {

    override fun check(reservationIds: List<String>): OrderTerminalCheckPort.TerminalCheck {
        val response = stub.withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
            .checkOrdersTerminal(TerminalCheckRequest.newBuilder().addAllReservationIds(reservationIds).build())
        return OrderTerminalCheckPort.TerminalCheck(
            terminalReservationIds = response.terminalReservationIdsList.toList(),
            cancelledReservationIds = response.cancelledReservationIdsList.toList()
        )
    }

    companion object {
        private const val DEADLINE_SECONDS = 5L
    }
}
