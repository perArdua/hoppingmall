package com.hoppingmall.order.order.service

import com.hoppingmall.order.port.GrpcCommandTransport
import org.junit.jupiter.api.DisplayName
import org.springframework.context.annotation.Import

@DisplayName("재고와 결제 명령을 HTTP로 보낼 때 부르는 쪽의 동작 (MySQL)")
@Import(GrpcCommandTransport::class)
class HttpStockCommandCallerContractTest : StockCommandCallerContract()
