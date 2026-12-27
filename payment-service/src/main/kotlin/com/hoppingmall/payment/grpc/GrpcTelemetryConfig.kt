package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcInterceptorOrder
import io.grpc.ClientInterceptor
import io.grpc.ServerInterceptor
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry
import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.springframework.boot.actuate.autoconfigure.tracing.ConditionalOnEnabledTracing
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration
@ConditionalOnEnabledTracing
class GrpcTelemetryConfig(private val openTelemetry: OpenTelemetry) {

    private val grpcTelemetry = GrpcTelemetry.create(openTelemetry)

    @Bean
    @GrpcGlobalServerInterceptor
    @Order(GrpcInterceptorOrder.TELEMETRY)
    fun otelGrpcServerInterceptor(): ServerInterceptor = grpcTelemetry.newServerInterceptor()

    @Bean
    @GrpcGlobalClientInterceptor
    @Order(GrpcInterceptorOrder.TELEMETRY)
    fun otelGrpcClientInterceptor(): ClientInterceptor = grpcTelemetry.newClientInterceptor()
}
