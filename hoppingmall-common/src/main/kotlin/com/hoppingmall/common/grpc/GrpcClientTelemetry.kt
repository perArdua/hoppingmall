package com.hoppingmall.common.grpc

import io.grpc.ClientInterceptor
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry
import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor
import org.springframework.context.annotation.Bean
import org.springframework.core.annotation.Order

class GrpcClientTelemetry {

    @Bean
    @GrpcGlobalClientInterceptor
    @Order(GrpcInterceptorOrder.TELEMETRY)
    fun otelGrpcClientInterceptor(openTelemetry: OpenTelemetry): ClientInterceptor =
        GrpcTelemetry.create(openTelemetry).newClientInterceptor()
}
