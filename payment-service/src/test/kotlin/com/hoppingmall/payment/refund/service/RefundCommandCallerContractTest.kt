package com.hoppingmall.payment.refund.service

import com.hoppingmall.payment.port.GrpcOrderCommandTransport
import com.hoppingmall.payment.port.GrpcProductCommandTransport
import org.junit.jupiter.api.DisplayName
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.context.annotation.Import

@DisplayName("재고와 통계와 주문 닫기를 gRPC로 보내는 환불 완료 이벤트의 처리 방식")
@ImportAutoConfiguration(JacksonAutoConfiguration::class)
@Import(GrpcProductCommandTransport::class, GrpcOrderCommandTransport::class)
class RefundCommandCallerContractTest : RefundCommandCallerContract()
