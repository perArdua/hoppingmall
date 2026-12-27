package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.port.HttpOrderCommandTransport
import com.hoppingmall.payment.port.HttpProductCommandTransport
import org.junit.jupiter.api.DisplayName
import org.springframework.context.annotation.Import

@DisplayName("HTTP로 보내는 명령의 결과마다 환불 완료 이벤트를 처리하는 방식")
@Import(HttpProductCommandTransport::class, HttpOrderCommandTransport::class)
class HttpRefundCommandCallerContractTest : RefundCommandCallerContract()
