package com.hoppingmall.order.order.service

import com.hoppingmall.order.port.HttpCommandTransport
import org.junit.jupiter.api.DisplayName
import org.springframework.context.annotation.Import

@DisplayName("재고 예약을 HTTP로 보낼 때 구매자가 받는 주문 답 (MySQL)")
@Import(HttpCommandTransport::class)
class HttpOrderCreationAnswerContractTest : OrderCreationAnswerContract()
