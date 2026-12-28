package com.hoppingmall.product.internal

import com.hoppingmall.product.grpc.GrpcInventoryCommandService
import com.hoppingmall.product.grpc.InventoryCommandRejections
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName

@DisplayName("예약은 gRPC로, 나머지는 HTTP로 받는 재고 명령이 지키는 약속")
class GrpcInventoryCommandEntryContractTest : InventoryCommandEntryContract() {

    private val server = InventoryCommandTestServer(
        GrpcInventoryCommandService(inventoryCommandService, InventoryCommandRejections(SimpleMeterRegistry()))
    )

    override val caller = GrpcInventoryCommandCaller(
        server, HttpInventoryCommandCaller(inventoryCommandService, appliedRequestKeyGuard)
    )

    @AfterEach
    fun stopServer() = server.close()
}
