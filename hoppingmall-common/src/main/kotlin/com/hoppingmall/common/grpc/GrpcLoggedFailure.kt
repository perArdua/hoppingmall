package com.hoppingmall.common.grpc

internal class GrpcLoggedFailure(errorCode: String) : RuntimeException(errorCode, null, false, false)
