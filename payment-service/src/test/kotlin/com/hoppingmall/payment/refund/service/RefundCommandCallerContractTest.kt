package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.port.GrpcProductCommandTransport
import com.hoppingmall.payment.port.HttpOrderCommandTransport
import org.junit.jupiter.api.DisplayName
import org.springframework.context.annotation.Import

@DisplayName("재고와 통계는 gRPC로, 주문 닫기는 HTTP로 보내는 환불 완료 이벤트의 처리 방식")
@Import(GrpcProductCommandTransport::class, HttpOrderCommandTransport::class)
class RefundCommandCallerContractTest : RefundCommandCallerContract()
