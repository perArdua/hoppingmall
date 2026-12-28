package com.hoppingmall.common.grpc

import org.springframework.boot.actuate.autoconfigure.tracing.ConditionalOnEnabledTracing
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor"])
@ConditionalOnEnabledTracing
@Import(GrpcClientTelemetry::class)
class GrpcClientTelemetryConfig
