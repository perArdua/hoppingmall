package com.hoppingmall.settlement.grpc

import com.hoppingmall.common.grpc.GrpcInterceptorOrder
import io.grpc.ClientInterceptor
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry
import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration
class GrpcTelemetryConfig(private val openTelemetry: OpenTelemetry) {

    @Bean
    @GrpcGlobalClientInterceptor
    @Order(GrpcInterceptorOrder.TELEMETRY)
    fun otelGrpcClientInterceptor(): ClientInterceptor = GrpcTelemetry.create(openTelemetry).newClientInterceptor()
}
