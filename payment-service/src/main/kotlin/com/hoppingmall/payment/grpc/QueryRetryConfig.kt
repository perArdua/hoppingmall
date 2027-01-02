package com.hoppingmall.payment.grpc

import com.hoppingmall.common.grpc.GrpcRetryConfig
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

@Configuration(proxyBeanMethods = false)
@Import(GrpcRetryConfig::class)
class QueryRetryConfig
