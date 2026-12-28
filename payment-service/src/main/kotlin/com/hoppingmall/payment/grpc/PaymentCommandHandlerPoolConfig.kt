package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcHandlerPool
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class PaymentCommandHandlerPoolConfig {

    @Bean
    fun paymentCancelHandlerPool(): GrpcHandlerPool =
        GrpcHandlerPool("payment-cancel", CANCEL_THREADS, PaymentCommandServiceGrpc.getCancelPaymentByOrderMethod())

    companion object {
        const val CANCEL_THREADS = 24
    }
}
