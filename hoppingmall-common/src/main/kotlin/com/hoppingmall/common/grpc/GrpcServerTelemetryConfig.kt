package com.hoppingmall.common.grpc

import io.grpc.ServerInterceptor
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor
import org.springframework.boot.actuate.autoconfigure.tracing.ConditionalOnEnabledTracing
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor"])
@ConditionalOnEnabledTracing
class GrpcServerTelemetryConfig {

    @Bean
    @GrpcGlobalServerInterceptor
    @Order(GrpcInterceptorOrder.TELEMETRY)
    fun otelGrpcServerInterceptor(openTelemetry: OpenTelemetry): ServerInterceptor =
        GrpcTelemetry.create(openTelemetry).newServerInterceptor()
}
