package com.hoppingmall.product.internal

import com.hoppingmall.product.grpc.GrpcInventoryCommandService
import com.hoppingmall.product.grpc.InventoryCommandRejections
import com.hoppingmall.product.grpc.InventoryCommandTestServer
import com.hoppingmall.product.grpc.reservationQueue
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.mockito.kotlin.mock

@DisplayName("gRPC로 받는 재고 명령이 지키는 약속")
class GrpcInventoryCommandEntryContractTest : InventoryCommandEntryContract() {

    private val server = InventoryCommandTestServer(
        GrpcInventoryCommandService(
            inventoryCommandService, reservationQueue(), mock(), appliedRequestKeyGuard, InventoryCommandRejections(SimpleMeterRegistry())
        )
    )

    override val caller = GrpcInventoryCommandCaller(server)

    @AfterEach
    fun stopServer() = server.close()
}
