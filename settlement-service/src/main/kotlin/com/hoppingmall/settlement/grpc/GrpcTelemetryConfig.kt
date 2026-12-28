package com.hoppingmall.settlement.grpc

import com.hoppingmall.common.grpc.GrpcClientTelemetry
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

@Configuration(proxyBeanMethods = false)
@Import(GrpcClientTelemetry::class)
class GrpcTelemetryConfig
