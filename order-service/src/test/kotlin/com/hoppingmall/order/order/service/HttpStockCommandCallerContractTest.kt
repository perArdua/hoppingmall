package com.hoppingmall.order.order.service

import com.hoppingmall.order.port.GrpcCommandTransport
import org.junit.jupiter.api.DisplayName
import org.springframework.context.annotation.Import

@DisplayName("재고 명령은 gRPC로, 결제 명령은 HTTP로 보낼 때 부르는 쪽의 동작 (MySQL)")
@Import(GrpcCommandTransport::class)
class HttpStockCommandCallerContractTest : StockCommandCallerContract()
